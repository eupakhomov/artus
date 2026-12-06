package de.pamir.agentic.ui.session;

import de.pamir.agentic.ui.config.SettingsService;
import de.pamir.agentic.ui.git.GitOpsService;
import de.pamir.agentic.ui.git.GitOpsService.PrCheckResult;
import de.pamir.agentic.ui.git.GitOpsService.PrCheckStatus;
import de.pamir.agentic.ui.journal.JournalPublisher;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Found live (phase 28): one transient gh failure stored ERROR, which was never polled again — and a review loop waited on it forever. */
class PrCheckPollingServiceTest {

	private final SessionRepository sessions = mock(SessionRepository.class);
	private final GitOpsService gitOps = mock(GitOpsService.class);
	private final JournalPublisher journal = mock(JournalPublisher.class);
	private final PrCheckPollingService poller = new PrCheckPollingService(sessions, mock(SettingsService.class), gitOps, journal, new ObjectMapper());
	private final SessionEntity session = SessionEntity.builder().id(UUID.randomUUID()).name("s").provider("claude").repoPath("/r")
			.worktreePath("/wt").state(SessionState.PARKED).prUrl("https://github.com/o/r/pull/1").prHeadSha("abc").prCheckStatus("PENDING").build();

	@Test
	void aTransientGhFailureKeepsTheStatusAndHeadAndOnlyRepeatedFailuresAreReported() {
		when(gitOps.checkPrStatus(any(), any())).thenReturn(new PrCheckResult(PrCheckStatus.ERROR, null));

		for (int i = 1; i < PrCheckPollingService.ERRORS_BEFORE_REPORTING; i++) {
			poller.checkOne(session);
		}
		verify(sessions, times(PrCheckPollingService.ERRORS_BEFORE_REPORTING - 1)).touchPrCheck(eq(session.id()), any());
		verify(sessions, never()).updatePrCheck(any(), any(), any(), any());

		poller.checkOne(session); // the fifth in a row: reported, with the head commit we knew
		verify(sessions).updatePrCheck(eq(session.id()), eq("ERROR"), eq("abc"), any());
		verify(journal).record(eq(session.id()), eq("pr_status_changed"), any());
	}

	@Test
	void anAnswerResetsTheFailureCount() {
		when(gitOps.checkPrStatus(any(), any())).thenReturn(new PrCheckResult(PrCheckStatus.ERROR, null),
				new PrCheckResult(PrCheckStatus.FAILURE, "abc"), new PrCheckResult(PrCheckStatus.ERROR, null));

		poller.checkOne(session);
		poller.checkOne(session);
		poller.checkOne(session);

		verify(sessions).updatePrCheck(eq(session.id()), eq("FAILURE"), eq("abc"), any());
		verify(sessions, never()).updatePrCheck(any(), eq("ERROR"), anyString(), any());
		verify(sessions, times(2)).touchPrCheck(eq(session.id()), any());
	}
}
