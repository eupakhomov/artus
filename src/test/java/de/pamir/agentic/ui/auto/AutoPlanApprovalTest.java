package de.pamir.agentic.ui.auto;

import de.pamir.agentic.ui.integration.TicketLaunchRepository;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Proposal 19: only an aggregate that an auto launch started, and only while the mode is auto, gets its plan approved by the backend. */
class AutoPlanApprovalTest {

	private final AutoSettingsService settings = mock(AutoSettingsService.class);
	private final TicketLaunchRepository launches = mock(TicketLaunchRepository.class);
	private final AutoPlanApproval gate = new AutoPlanApproval(settings, launches);
	private final UUID aggregate = UUID.randomUUID();

	private void mode(String mode) {
		AutoConfig d = AutoConfig.defaults();
		when(settings.current()).thenReturn(new AutoConfig(mode, d.filters(), 10, d.rubric(), 0.75, d.router(), d.session(), d.linear(), d.limits()));
	}

	@Test
	void anAutoLaunchedAggregateIsApprovedOnlyInAutoMode() {
		when(launches.autoSessionIds()).thenReturn(List.of(aggregate));

		mode("auto");
		assertThat(gate.approves(aggregate)).isTrue();
		mode("approve");
		assertThat(gate.approves(aggregate)).isFalse();
		mode("off");
		assertThat(gate.approves(aggregate)).isFalse();
	}

	@Test
	void anAggregateAPersonStartedIsNeverApprovedByTheBackend() {
		when(launches.autoSessionIds()).thenReturn(List.of(UUID.randomUUID()));
		mode("auto");

		assertThat(gate.approves(aggregate)).isFalse();
	}

	@Test
	void anUnattendedAggregateMayReadItsTicketButNeverWriteToLinear() {
		when(launches.autoSessionIds()).thenReturn(List.of(aggregate));
		mode("auto");

		assertThat(gate.approvesTool(aggregate, "mcp__linear__get_issue")).isTrue();
		assertThat(gate.approvesTool(aggregate, "mcp__linear__list_comments")).isTrue();
		assertThat(gate.approvesTool(aggregate, "mcp__linear__save_comment")).isFalse();
		assertThat(gate.approvesTool(aggregate, "mcp__memory__spawn_child_session")).isFalse();
		mode("approve");
		assertThat(gate.approvesTool(aggregate, "mcp__linear__get_issue")).isFalse();
		assertThat(gate.approvesTool(UUID.randomUUID(), "mcp__linear__get_issue")).isFalse();
	}
}
