package de.pamir.agentic.ui.session;

import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.ai.mcp.annotation.McpToolParam;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.NoSuchElementException;
import java.util.UUID;

/**
 * The review loop's two tools (docs/plan/phase-28 proposals 10/11), on the same in-process MCP server as memory and
 * orchestration. Both are answered without a prompt: Claude sessions get them in {@code allowedTools}, every provider
 * (Codex has no allowedTools) gets them approved backend-side — see {@code SessionService.autoApproveLoopTool}.
 */
@Component
public class ReviewLoopMcpTools {

	/** {@code service} is required in a cross-service review (one of the service names in INDEX.md, or {@code cross-service}); ignored otherwise. */
	public record FindingParam(String severity, String path, Integer line, String body, String service) {
	}

	private final ReviewLoopService loop;

	public ReviewLoopMcpTools(ReviewLoopService loop) {
		this.loop = loop;
	}

	@McpTool(name = "request_review",
			annotations = @McpTool.McpAnnotations(title = "Request review", readOnlyHint = false, destructiveHint = false, idempotentHint = false, openWorldHint = false),
			description = "Development sessions with a review loop only: ask for a review of your COMMITTED work (refused while "
					+ "your worktree is dirty — commit first). A reviewer checks the exact commit; its findings arrive later as a new "
					+ "message. After fixing them, commit and call this again. Calling it with nothing new committed means you "
					+ "decline the outstanding findings and moves the loop on. END YOUR TURN after calling it.")
	public String requestReview(
			@McpToolParam(required = true, description = "Your session id, given in your system prompt")
			String sessionId,
			@McpToolParam(required = false, description = "What to look at; in later rounds which finding ids you fixed and which you declined, with a reason")
			String notes) {
		return loop.requestReview(parse(sessionId), notes);
	}

	@McpTool(name = "submit_review",
			annotations = @McpTool.McpAnnotations(title = "Submit review", readOnlyHint = false, destructiveHint = false, idempotentHint = false, openWorldHint = false),
			description = "Loop reviewer sessions only: report the result of this review round to the developer. verdict is "
					+ "'approve' or 'changes_requested'; findings are [{severity: blocker|major|minor|nit, path, line, body}]. "
					+ "'approve' may not carry blocker/major findings. In a CROSS-SERVICE review every finding also needs `service`: "
					+ "one of the service names listed in INDEX.md, or 'cross-service' for a problem between services. Call exactly once per "
					+ "round, then end your turn.")
	public String submitReview(
			@McpToolParam(required = true, description = "Your session id, given in your system prompt")
			String sessionId,
			@McpToolParam(required = true, description = "approve | changes_requested")
			String verdict,
			@McpToolParam(required = true, description = "Short summary of the review")
			String summary,
			@McpToolParam(required = false, description = "Findings: [{severity, path, line?, body, service?}] — service is required in a cross-service review")
			List<FindingParam> findings) {
		List<ReviewLoopService.FindingInput> inputs = findings == null ? List.of() : findings.stream()
				.map(f -> new ReviewLoopService.FindingInput(f.severity(), f.path(), f.line(), f.body(), f.service())).toList();
		return loop.submitReview(parse(sessionId), verdict, summary, inputs);
	}

	private static UUID parse(String sessionId) {
		try {
			return UUID.fromString(sessionId);
		} catch (IllegalArgumentException | NullPointerException e) {
			throw new IllegalArgumentException("sessionId is not a valid session id: " + sessionId);
		}
	}
}
