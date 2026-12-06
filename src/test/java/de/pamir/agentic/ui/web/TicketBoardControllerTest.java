package de.pamir.agentic.ui.web;

import de.pamir.agentic.ui.integration.TicketImportService;
import de.pamir.agentic.ui.integration.TicketLaunchService;
import de.pamir.agentic.ui.journal.EventJournal;
import de.pamir.agentic.ui.session.SessionEntity;
import de.pamir.agentic.ui.session.SessionRepository;
import de.pamir.agentic.ui.session.SessionState;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Phase 28 track T: the board's join of Linear tickets with their sessions (any case, any state) and pending launches. */
class TicketBoardControllerTest {

	@Test
	void everyTicketIsJoinedWithItsSessionsBySessionTicketRefIgnoringCase() {
		TicketImportService tickets = mock(TicketImportService.class);
		SessionRepository sessions = mock(SessionRepository.class);
		EventJournal journal = mock(EventJournal.class);
		TicketLaunchService launches = mock(TicketLaunchService.class);
		when(tickets.listMyTickets(true)).thenReturn(new TicketImportService.TicketList(
				List.of(new TicketImportService.TicketSummary("ENG-1", "A", "Todo"), new TicketImportService.TicketSummary("ENG-2", "B", "Todo")), Instant.now(), false));
		SessionEntity open = SessionEntity.builder().id(UUID.randomUUID()).name("ENG-1").provider("claude").repoPath("/r").branch("b").baseBranch("main")
				.worktreePath("/w").state(SessionState.IDLE).kind("user").ticketRef("eng-1").reviewState("bot_waiting").prUrl("https://github.com/o/r/pull/1").build();
		SessionEntity closed = open.toBuilder().id(UUID.randomUUID()).state(SessionState.CLOSED).reviewState(null).build();
		when(sessions.findByTicketRefs(List.of("ENG-1", "ENG-2"))).thenReturn(List.of(open, closed));
		when(journal.costToDate(any())).thenReturn(new BigDecimal("1.25"));
		when(launches.pending()).thenReturn(List.of());
		when(launches.teamServices()).thenReturn(Map.of("ENG", List.of("/eco/orders")));

		TicketBoardController.Board board = new TicketBoardController(tickets, sessions, journal, launches, mock(de.pamir.agentic.ui.review.ReviewRoundRepository.class)).board(true);

		assertThat(board.sessions()).containsOnlyKeys("ENG-1"); // ENG-2 has none
		assertThat(board.sessions().get("ENG-1")).extracting(TicketBoardController.SessionCell::state).containsExactly("IDLE", "CLOSED");
		assertThat(board.sessions().get("ENG-1").get(0).reviewState()).isEqualTo("bot_waiting");
		assertThat(board.sessions().get("ENG-1").get(0).reviewNote()).isNull();
		assertThat(board.sessions().get("ENG-1").get(0).costUsd()).isEqualByComparingTo("1.25");
		assertThat(board.teamServices()).containsKey("ENG");
		verify(tickets).listMyTickets(true); // Refresh bypasses the cache
	}
}
