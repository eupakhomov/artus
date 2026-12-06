package de.pamir.agentic.ui.session;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * The layer the loop tests skipped: what the MCP tool hands to the service. Found live — the tool's finding record had no
 * {@code service}, so a cross-service reviewer's every submit_review was rejected as "needs a service".
 */
class ReviewLoopMcpToolsTest {

	private final ReviewLoopService loop = mock(ReviewLoopService.class);
	private final ReviewLoopMcpTools tools = new ReviewLoopMcpTools(loop);

	@Test
	void submitReviewPassesEachFindingsServiceThrough() {
		UUID reviewer = UUID.randomUUID();
		tools.submitReview(reviewer.toString(), "changes_requested", "the seam is broken",
				List.of(new ReviewLoopMcpTools.FindingParam("blocker", "orders.js", 4, "cents vs euros", "cross-service"),
						new ReviewLoopMcpTools.FindingParam("minor", "billing.js", null, "naming", "billing")));

		@SuppressWarnings("unchecked")
		ArgumentCaptor<List<ReviewLoopService.FindingInput>> inputs = ArgumentCaptor.forClass(List.class);
		verify(loop).submitReview(eq(reviewer), eq("changes_requested"), eq("the seam is broken"), inputs.capture());
		assertThat(inputs.getValue()).extracting(ReviewLoopService.FindingInput::service).containsExactly("cross-service", "billing");
		assertThat(inputs.getValue().get(0).line()).isEqualTo(4);
	}

	@Test
	void aSingleSessionReviewMayOmitTheServiceAndNoFindingsIsFine() {
		UUID reviewer = UUID.randomUUID();
		tools.submitReview(reviewer.toString(), "approve", "ok", null);
		verify(loop).submitReview(eq(reviewer), eq("approve"), eq("ok"), eq(List.of()));
		tools.submitReview(reviewer.toString(), "changes_requested", "x", List.of(new ReviewLoopMcpTools.FindingParam("major", "A", 1, "b", null)));
		verify(loop).submitReview(eq(reviewer), eq("changes_requested"), eq("x"), any());
	}

	@Test
	void aBadSessionIdIsAToolError() {
		assertThatThrownBy(() -> tools.submitReview("nope", "approve", "x", List.of())).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> tools.requestReview(null, "n")).isInstanceOf(IllegalArgumentException.class);
	}
}
