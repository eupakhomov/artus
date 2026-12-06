package de.pamir.agentic.ui.session;

import de.pamir.agentic.ui.git.GitOpsService;
import de.pamir.agentic.ui.review.ReviewRoundRepository;
import de.pamir.agentic.ui.review.ReviewRoundRepository.Round;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ReviewPrServiceTest {

	private final ObjectMapper mapper = new ObjectMapper();

	private Round round(int n, String verdict, String findingsJson, String answer) {
		return new Round(UUID.randomUUID(), UUID.randomUUID(), "A", n, "completed", "sha" + n, null, verdict, "summary " + n,
				mapper.readTree(findingsJson), null, null, null, answer, Instant.now(), Instant.now());
	}

	@Test
	void noReviewedRoundMeansNoSection() {
		assertThat(ReviewPrService.reviewSection(List.of())).isEmpty();
		Round failed = new Round(UUID.randomUUID(), UUID.randomUUID(), "A", 1, "failed", "s", null, null, null, null, null, null, null, null, Instant.now(), null);
		assertThat(ReviewPrService.reviewSection(List.of(failed))).isEmpty();
	}

	@Test
	void aLastReviewThatAskedForChangesIsLabelledNotReReviewedWithTheDevelopersAnswer() {
		String section = ReviewPrService.reviewSection(List.of(
				round(1, "changes_requested", "[]", null),
				round(2, "changes_requested", "[{\"id\":\"R2-1\",\"severity\":\"major\",\"path\":\"A.java\",\"line\":7,\"body\":\"ping @octocat about the NPE\"}]",
						"fixed R2-1 partly; declined none")));

		assertThat(section).contains("2 rounds", "Last review — not re-reviewed", "R2-1", "A.java:7", "major",
				"Developer's answer: fixed R2-1 partly");
		assertThat(section).doesNotContain("@octocat").contains("@​octocat"); // nobody gets notified as the user
	}

	@Test
	void anApprovedReviewShowsOnlyOptionalRemarksAndNeverTheNotReReviewedTitle() {
		String approved = ReviewPrService.reviewSection(List.of(round(1, "approve", "[]", null)));
		assertThat(approved).contains("approved").doesNotContain("not re-reviewed");

		String withNits = ReviewPrService.reviewSection(List.of(round(1, "approve",
				"[{\"id\":\"R1-1\",\"severity\":\"nit\",\"path\":\"B\",\"body\":\"rename\"}]", null)));
		assertThat(withNits).contains("Remaining remarks (optional)", "R1-1").doesNotContain("not re-reviewed");
	}

	@Test
	void theSectionIsCapped() {
		StringBuilder many = new StringBuilder("[");
		for (int i = 0; i < 50; i++) {
			many.append(i == 0 ? "" : ",").append("{\"id\":\"R1-").append(i).append("\",\"severity\":\"minor\",\"path\":\"F.java\",\"body\":\"")
					.append("x".repeat(400)).append("\"}");
		}
		assertThat(ReviewPrService.reviewSection(List.of(round(1, "changes_requested", many + "]", null))).length())
				.isLessThanOrEqualTo(ReviewPrService.MAX_SECTION + 2);
	}

	// ---- openOrPush

	private SessionEntity dev(String prUrl, String prHead) {
		return SessionEntity.builder().id(UUID.randomUUID()).name("d").provider("claude").repoPath("/repo").branch("feat/x")
				.baseBranch("main").worktreePath("/wt/d").state(SessionState.IDLE).prUrl(prUrl).prHeadSha(prHead).build();
	}

	@Test
	void anExistingPrOnlyGetsNewCommitsPushedAndTheCiPollerReArmed() {
		GitOpsService git = mock(GitOpsService.class);
		SessionRepository sessions = mock(SessionRepository.class);
		SessionEntity d = dev("https://github.com/o/r/pull/1", "old");
		when(git.headSha(any())).thenReturn("new");
		ReviewPrService svc = new ReviewPrService(sessions, git, mock(GitAssistService.class), mock(ReviewRoundRepository.class));

		ReviewPrService.Outcome out = svc.openOrPush(d);

		assertThat(out.opened()).isFalse();
		verify(git).push(Path.of("/wt/d"), "feat/x");
		verify(sessions).attachPr(d.id(), d.prUrl(), "new");
		verify(git, never()).createPullRequest(any(), anyString(), anyString(), anyString());
	}

	@Test
	void aPrThatAlreadyExistsForTheBranchIsAdoptedNotCreatedAgain() {
		GitOpsService git = mock(GitOpsService.class);
		SessionRepository sessions = mock(SessionRepository.class);
		SessionEntity d = dev(null, null);
		when(git.resolvePr(any(), eq("feat/x"))).thenReturn(java.util.Optional.of(
				new GitOpsService.PrInfo(7, "t", "feat/x", "main", "https://github.com/o/r/pull/7", "me", false)));
		when(git.headSha(any())).thenReturn("h9");

		ReviewPrService.Outcome out = new ReviewPrService(sessions, git, mock(GitAssistService.class), mock(ReviewRoundRepository.class)).openOrPush(d);

		assertThat(out.opened()).isFalse();
		assertThat(out.url()).endsWith("/pull/7");
		verify(git).push(Path.of("/wt/d"), "feat/x");
		verify(sessions).attachPr(d.id(), "https://github.com/o/r/pull/7", "h9");
		verify(git, never()).createPullRequest(any(), anyString(), anyString(), anyString());
	}

	@Test
	void anUnchangedHeadPushesNothing() {
		GitOpsService git = mock(GitOpsService.class);
		when(git.headSha(any())).thenReturn("same");
		new ReviewPrService(mock(SessionRepository.class), git, mock(GitAssistService.class), mock(ReviewRoundRepository.class))
				.openOrPush(dev("https://github.com/o/r/pull/1", "same"));
		verify(git, never()).push(any(), anyString());
	}

	@Test
	void aNewPrUsesTheDraftPlusTheReviewSectionAndIsAttached() {
		GitOpsService git = mock(GitOpsService.class);
		SessionRepository sessions = mock(SessionRepository.class);
		GitAssistService assist = mock(GitAssistService.class);
		ReviewRoundRepository rounds = mock(ReviewRoundRepository.class);
		SessionEntity d = dev(null, null);
		when(git.status(any(), eq("main"))).thenReturn(new GitOpsService.GitStatus("feat/x", List.of(), null, 0, 0, 2));
		when(assist.suggestPr(d.id(), SystemTurnLane.BACKGROUND)).thenReturn(new GitAssistService.PrSuggestion("Add X", "Adds X, thanks @alice"));
		when(rounds.list(d.id())).thenReturn(List.of(round(1, "approve", "[]", null)));
		when(git.createPullRequest(any(), eq("feat/x"), eq("Add X"), anyString())).thenReturn("https://github.com/o/r/pull/9");
		when(git.headSha(any())).thenReturn("h1");

		ReviewPrService.Outcome out = new ReviewPrService(sessions, git, assist, rounds).openOrPush(d);

		assertThat(out.opened()).isTrue();
		assertThat(out.url()).endsWith("/pull/9");
		var body = org.mockito.ArgumentCaptor.forClass(String.class);
		verify(git).createPullRequest(any(), eq("feat/x"), eq("Add X"), body.capture());
		assertThat(body.getValue()).contains("Adds X").contains("Self-review").doesNotContain("@alice");
		verify(sessions).attachPr(d.id(), "https://github.com/o/r/pull/9", "h1");
	}

	@Test
	void aFailedDraftFallsBackToTheCommitList() {
		GitOpsService git = mock(GitOpsService.class);
		GitAssistService assist = mock(GitAssistService.class);
		SessionEntity d = dev(null, null);
		when(git.status(any(), anyString())).thenReturn(new GitOpsService.GitStatus("feat/x", List.of(), null, 0, 0, 1));
		when(assist.suggestPr(any(), any())).thenThrow(new IllegalStateException("busy"));
		when(git.logVsBase(any(), anyString(), anyInt())).thenReturn(List.of(new GitOpsService.LogEntry("h", "Fix the thing", "a", "d")));
		when(git.createPullRequest(any(), anyString(), anyString(), anyString())).thenReturn("https://github.com/o/r/pull/3");
		ReviewRoundRepository rounds = mock(ReviewRoundRepository.class);
		when(rounds.list(any())).thenReturn(List.of());

		new ReviewPrService(mock(SessionRepository.class), git, assist, rounds).openOrPush(d);

		verify(git).createPullRequest(any(), eq("feat/x"), eq("Fix the thing"), org.mockito.ArgumentMatchers.contains("Fix the thing"));
	}

	@Test
	void noCommitsBeyondBaseIsRefused() {
		GitOpsService git = mock(GitOpsService.class);
		when(git.status(any(), anyString())).thenReturn(new GitOpsService.GitStatus("feat/x", List.of(), null, 0, 0, 0));
		assertThatThrownBy(() -> new ReviewPrService(mock(SessionRepository.class), git, mock(GitAssistService.class),
				mock(ReviewRoundRepository.class)).openOrPush(dev(null, null))).hasMessageContaining("no commits");
	}
}
