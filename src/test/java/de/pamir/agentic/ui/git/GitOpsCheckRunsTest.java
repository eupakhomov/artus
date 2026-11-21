package de.pamir.agentic.ui.git;

import de.pamir.agentic.ui.git.GitOpsService.PublishChecks;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

class GitOpsCheckRunsTest {

	private final ObjectMapper mapper = new ObjectMapper();

	private GitOpsService.MergeCommitChecks sum(String json) {
		return GitOpsService.summarizeCheckRuns(mapper.readTree(json));
	}

	@Test
	void noRunsIsNoneNotSuccess() {
		assertThat(sum("{\"total_count\":0,\"check_runs\":[]}").status()).isEqualTo(PublishChecks.NONE);
		assertThat(sum("{}").status()).isEqualTo(PublishChecks.NONE);
	}

	@Test
	void everyRunCompletedAndGreenIsSuccess_neutralAndSkippedCount() {
		var r = sum("{\"check_runs\":[{\"status\":\"completed\",\"conclusion\":\"success\",\"html_url\":\"u1\"},"
				+ "{\"status\":\"completed\",\"conclusion\":\"skipped\",\"html_url\":\"u2\"},{\"status\":\"completed\",\"conclusion\":\"neutral\",\"html_url\":\"u3\"}]}");
		assertThat(r.status()).isEqualTo(PublishChecks.SUCCESS);
		assertThat(r.url()).isEqualTo("u3");
	}

	@Test
	void anUnfinishedRunMakesItPending_butAFailureBeatsPending() {
		assertThat(sum("{\"check_runs\":[{\"status\":\"completed\",\"conclusion\":\"success\"},{\"status\":\"in_progress\"}]}").status())
				.isEqualTo(PublishChecks.PENDING);
		var failed = sum("{\"check_runs\":[{\"status\":\"queued\"},{\"status\":\"completed\",\"conclusion\":\"failure\",\"html_url\":\"bad\"}]}");
		assertThat(failed.status()).isEqualTo(PublishChecks.FAILURE);
		assertThat(failed.url()).isEqualTo("bad");
	}

	@Test
	void everyKindOfBadConclusionIsAFailure() {
		for (String c : new String[] {"failure", "timed_out", "cancelled", "action_required", "startup_failure", "stale"}) {
			assertThat(sum("{\"check_runs\":[{\"status\":\"completed\",\"conclusion\":\"" + c + "\"}]}").status()).as(c).isEqualTo(PublishChecks.FAILURE);
		}
	}
}
