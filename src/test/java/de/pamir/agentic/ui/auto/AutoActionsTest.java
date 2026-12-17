package de.pamir.agentic.ui.auto;

import de.pamir.agentic.ui.auto.TicketTriageRepository.Triage;
import de.pamir.agentic.ui.integration.LinearApiClient;
import de.pamir.agentic.ui.integration.TicketImportService;
import de.pamir.agentic.ui.integration.TicketLaunchRepository;
import de.pamir.agentic.ui.integration.TicketLaunchService;
import de.pamir.agentic.ui.integration.TicketLaunched;
import de.pamir.agentic.ui.review.ReviewSettingsService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Phase 29 gate P: what a click on Start / Post questions does, and what Linear is told once the session exists. */
class AutoActionsTest {

	private final ObjectMapper mapper = new JsonMapper();
	private TicketTriageRepository triage;
	private LinearApiClient linear;
	private TicketLaunchService launches;
	private TicketImportService imports;
	private AutoSettingsService settings;
	private ReviewSettingsService reviewSettings;
	private AutoActions actions;
	private AutoConfig config;

	@BeforeEach
	void setUp() {
		triage = mock(TicketTriageRepository.class);
		linear = mock(LinearApiClient.class);
		launches = mock(TicketLaunchService.class);
		imports = mock(TicketImportService.class);
		settings = mock(AutoSettingsService.class);
		reviewSettings = mock(ReviewSettingsService.class);
		actions = new AutoActions(triage, linear, launches, imports, settings, reviewSettings, mapper);
		config = withMode("approve");
		when(settings.current()).thenAnswer(i -> config);
		when(reviewSettings.defaults()).thenReturn(mapper.createObjectNode());
		when(imports.templatedBranch(anyString())).thenReturn(Optional.empty());
		when(triage.transition(anyString(), anyString(), anyString(), any())).thenReturn(true);
		when(launches.enqueueAuto(any(), any(), any(), any())).thenAnswer(i -> launch());
	}

	private static AutoConfig withMode(String mode) {
		AutoConfig d = AutoConfig.defaults();
		return new AutoConfig(mode, d.filters(), 10, d.rubric(), 0.75, d.router(), d.session(), d.linear(), d.limits());
	}

	private static TicketLaunchRepository.Launch launch() {
		return new TicketLaunchRepository.Launch(UUID.randomUUID(), "TES-1", "t", null, List.of(), null, "b", "p", null,
				new JsonMapper().createObjectNode(), null, "queued", null, null, null, Instant.now(), Instant.now(), "auto", null);
	}

	private Triage row(String state, String verdictJson, String commentId) {
		return new Triage("TES-1", "issue-1", "team-1", "Count the files", "h", state, verdictJson == null ? null : mapper.readTree(verdictJson), null, null,
				commentId, null, BigDecimal.ZERO, mapper.createArrayNode(), Instant.now(), Instant.now());
	}

	private static final String READY_ONE = "{\"verdict\":\"ready\",\"summary\":\"clear\",\"confidence\":0.9,"
			+ "\"dod\":[{\"item\":\"the count is posted\",\"check\":\"a comment with a number\"}],\"services\":[{\"name\":\"orders\",\"path\":\"/eco/orders\",\"why\":\"x\"}],"
			+ "\"questions\":[]}";
	private static final String NEEDS = "{\"verdict\":\"needs_info\",\"summary\":\"vague\",\"confidence\":0.9,\"dod\":[],\"services\":[],\"questions\":[\"Which service?\",\"Since when? @bob\"]}";

	// ------------------------------------------------------------------ post questions

	@Test
	void questionsAreLabelledAndPostedAsOneCommentThenEditedInPlace() {
		when(linear.labelId("team-1", "needs-info")).thenReturn("label-1");
		when(linear.createComment(eq("issue-1"), anyString())).thenReturn("comment-1");
		when(triage.find("TES-1")).thenReturn(Optional.of(row("needs_info", NEEDS, null)));

		actions.postQuestions("tes-1");

		ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
		verify(linear).addLabel("issue-1", "label-1");
		verify(linear).createComment(eq("issue-1"), body.capture());
		assertThat(body.getValue()).contains("1. Which service?").contains("2. Since when?").doesNotContain("@bob"); // mentions defanged
		verify(triage).setComment("TES-1", "comment-1", "questions posted to the ticket");

		when(triage.find("TES-1")).thenReturn(Optional.of(row("needs_info", NEEDS, "comment-1")));
		actions.postQuestions("TES-1");
		verify(linear).updateComment(eq("comment-1"), anyString()); // not a second comment
		verify(linear, org.mockito.Mockito.times(1)).createComment(anyString(), anyString());
	}

	@Test
	void questionsAreOnlyPostedInApproveModeForATicketThatHasThem() {
		when(triage.find("TES-1")).thenReturn(Optional.of(row("ready", READY_ONE, null)));
		assertThatThrownBy(() -> actions.postQuestions("TES-1")).hasMessageContaining("has questions to post");

		when(triage.find("TES-1")).thenReturn(Optional.of(row("needs_info", NEEDS, null)));
		config = withMode("shadow");
		assertThatThrownBy(() -> actions.postQuestions("TES-1")).hasMessageContaining("switch to approve");
		verify(linear, never()).createComment(anyString(), anyString());
	}

	@Test
	void aLinearFailureWhilePostingIsReportedNotSwallowed() {
		when(linear.labelId(anyString(), anyString())).thenThrow(new LinearApiClient.LinearApiException("HTTP 500", false));
		when(triage.find("TES-1")).thenReturn(Optional.of(row("needs_info", NEEDS, null)));
		assertThatThrownBy(() -> actions.postQuestions("TES-1")).hasMessageContaining("Linear refused");
		verify(triage, never()).setComment(anyString(), anyString(), anyString());
	}

	// ------------------------------------------------------------------ start

	@Test
	void oneConfidentServiceStartsADevelopmentSessionInDockerWithTheDodInThePrompt() {
		when(triage.find("TES-1")).thenReturn(Optional.of(row("ready", READY_ONE, null)));

		actions.start("TES-1", false);

		ArgumentCaptor<TicketLaunchService.Item> item = ArgumentCaptor.forClass(TicketLaunchService.Item.class);
		ArgumentCaptor<JsonNode> overrides = ArgumentCaptor.forClass(JsonNode.class);
		ArgumentCaptor<JsonNode> dod = ArgumentCaptor.forClass(JsonNode.class);
		verify(launches).enqueueAuto(item.capture(), overrides.capture(), any(), dod.capture());
		assertThat(item.getValue().servicePaths()).containsExactly("/eco/orders");
		assertThat(item.getValue().branch()).isEqualTo("tes-1-count-the-files");
		assertThat(item.getValue().prompt()).contains("TES-1").contains("## Definition of done").contains("- [ ] the count is posted — check: a comment with a number");
		assertThat(dod.getValue()).hasSize(1);
		ObjectNode o = (ObjectNode) overrides.getValue();
		assertThat(o.path("dockerEnabled").asBoolean()).isTrue();
		assertThat(o.path("permissionMode").asText()).isEqualTo("bypassPermissions");
		assertThat(o.path("childPermissionMode").asText()).isEqualTo("bypassPermissions");
		assertThat(o.path("costBudgetUsd").asDouble()).isEqualTo(15.0);
		verify(triage).transition("TES-1", "ready", "approved", null);
		verify(triage).setLaunch(eq("TES-1"), any());
	}

	@Test
	void anAutoStartedSessionGetsTheDefaultReviewLoopSoThatAPullRequestIsOpened() {
		when(triage.find("TES-1")).thenReturn(Optional.of(row("ready", READY_ONE, null)));
		when(reviewSettings.botProfiles()).thenReturn(List.of(new de.pamir.agentic.ui.review.BotProfile("moss-review", List.of("bot[bot]"), "on_open",
				"on_push", null, "review", null, null, null, null, "all", java.util.Map.of())));

		actions.start("TES-1", false);

		ArgumentCaptor<JsonNode> overrides = ArgumentCaptor.forClass(JsonNode.class);
		verify(launches).enqueueAuto(any(), overrides.capture(), any(), any());
		JsonNode review = overrides.getValue().path("review");
		assertThat(review.path("self").path("enabled").asBoolean()).isTrue();
		assertThat(review.path("openPr").asText()).isEqualTo("auto");
		assertThat(review.path("ci").path("fix").asBoolean()).isTrue();
		assertThat(review.path("bot").path("enabled").asBoolean()).isTrue();
		assertThat(review.path("bot").path("profile").asText()).isEqualTo("moss-review");
	}

	@Test
	void withoutABotProfileTheDefaultLoopHasNoBotAndConfiguredReviewSettingsWin() {
		when(triage.find("TES-1")).thenReturn(Optional.of(row("ready", READY_ONE, null)));
		when(reviewSettings.botProfiles()).thenReturn(List.of());
		actions.start("TES-1", false);
		ArgumentCaptor<JsonNode> first = ArgumentCaptor.forClass(JsonNode.class);
		verify(launches).enqueueAuto(any(), first.capture(), any(), any());
		assertThat(first.getValue().path("review").path("bot").path("enabled").asBoolean()).isFalse();
		assertThat(first.getValue().path("review").path("self").path("enabled").asBoolean()).isTrue();

		org.mockito.Mockito.clearInvocations(launches);
		JsonNode configured = mapper.readTree("{\"self\":{\"enabled\":false},\"openPr\":\"manual\",\"bot\":{\"enabled\":false},\"ci\":{\"fix\":true}}");
		when(reviewSettings.defaults()).thenReturn(configured);
		when(triage.find("TES-1")).thenReturn(Optional.of(row("ready", READY_ONE, null)));
		actions.start("TES-1", false);
		ArgumentCaptor<JsonNode> second = ArgumentCaptor.forClass(JsonNode.class);
		verify(launches).enqueueAuto(any(), second.capture(), any(), any());
		assertThat(second.getValue().path("review").path("openPr").asText()).isEqualTo("manual");
	}

	@Test
	void noServiceSeveralOrAnUnsureOneStartAnAggregateThatDecides() {
		String none = READY_ONE.replace("\"services\":[{\"name\":\"orders\",\"path\":\"/eco/orders\",\"why\":\"x\"}]", "\"services\":[]");
		String unsure = READY_ONE.replace("\"confidence\":0.9", "\"confidence\":0.5");
		String two = READY_ONE.replace("\"why\":\"x\"}]", "\"why\":\"x\"},{\"name\":\"billing\",\"path\":\"/eco/billing\",\"why\":\"y\"}]");
		for (String verdict : List.of(none, unsure, two)) {
			org.mockito.Mockito.clearInvocations(launches);
			when(triage.find("TES-1")).thenReturn(Optional.of(row("ready", verdict, null)));
			actions.start("TES-1", false);
			ArgumentCaptor<TicketLaunchService.Item> item = ArgumentCaptor.forClass(TicketLaunchService.Item.class);
			verify(launches).enqueueAuto(item.capture(), any(), any(), any());
			assertThat(item.getValue().servicePaths()).as(verdict).isEmpty();
		}
		// the unsure single hint still reaches the aggregate, as a suggestion
		org.mockito.Mockito.clearInvocations(launches);
		when(triage.find("TES-1")).thenReturn(Optional.of(row("ready", unsure, null)));
		actions.start("TES-1", false);
		ArgumentCaptor<TicketLaunchService.Item> item = ArgumentCaptor.forClass(TicketLaunchService.Item.class);
		verify(launches).enqueueAuto(item.capture(), any(), any(), any());
		assertThat(item.getValue().prompt()).contains("suggested these services").contains("/eco/orders");
	}

	@Test
	void aTicketTheRouterDidNotPassNeedsStartAnywayAndShadowStartsNothing() {
		when(triage.find("TES-1")).thenReturn(Optional.of(row("needs_info", NEEDS, null)));
		assertThatThrownBy(() -> actions.start("TES-1", false)).hasMessageContaining("Start anyway");
		verify(launches, never()).enqueueAuto(any(), any(), any(), any());

		actions.start("TES-1", true);
		verify(launches).enqueueAuto(any(), any(), any(), org.mockito.ArgumentMatchers.isNull()); // no DoD: none was written

		config = withMode("shadow");
		when(triage.find("TES-1")).thenReturn(Optional.of(row("ready", READY_ONE, null)));
		assertThatThrownBy(() -> actions.start("TES-1", false)).hasMessageContaining("switch to approve");
	}

	@Test
	void aLaunchThatCannotBeQueuedLeavesTheVerdictAsItWas() {
		when(triage.find("TES-1")).thenReturn(Optional.of(row("ready", READY_ONE, null)));
		when(launches.enqueueAuto(any(), any(), any(), any())).thenThrow(new IllegalStateException("boom"));

		assertThatThrownBy(() -> actions.start("TES-1", false)).hasMessage("boom");

		verify(triage).transition("TES-1", "approved", "ready", null);
	}

	@Test
	void theConfiguredBranchTemplateWinsThenTheRoutersNameThenRefAndTitle() {
		Triage t = row("ready", READY_ONE, null);
		when(imports.templatedBranch(anyString())).thenReturn(Optional.of("evgeny/TES-1-count-the-files"));
		assertThat(actions.branchFor(t, "Count the files", mapper.readTree("{\"branchName\":\"router-name\"}"))).isEqualTo("evgeny/TES-1-count-the-files");

		when(imports.templatedBranch(anyString())).thenReturn(Optional.empty());
		assertThat(actions.branchFor(t, "Count the files", mapper.readTree("{\"branchName\":\"router-name\"}"))).isEqualTo("router-name");
		assertThat(actions.branchFor(t, "Count the files!! in (customer-activity)", mapper.createObjectNode())).isEqualTo("tes-1-count-the-files-in-customer-activity");
		assertThat(actions.branchFor(t, "x".repeat(200), mapper.createObjectNode()).length()).isLessThanOrEqualTo(AutoActions.MAX_BRANCH);
	}

	// ------------------------------------------------------------------ after the session exists

	@Test
	void onceStartedTheTicketIsAssignedMovedAndTheNeedsInfoLabelTakenOff() {
		when(triage.find("TES-1")).thenReturn(Optional.of(row("approved", READY_ONE, "comment-1")));
		when(linear.workflowStateId("team-1", "started")).thenReturn("state-started");
		when(linear.viewerId()).thenReturn("me");
		when(linear.findLabelId("team-1", "needs-info")).thenReturn("label-1");

		actions.launched(new TicketLaunched(UUID.randomUUID(), "TES-1", "auto", UUID.randomUUID()));

		verify(triage).transition("TES-1", "approved", "launched", null);
		verify(linear).updateIssue("issue-1", "state-started", "me");
		verify(linear).removeLabel("issue-1", "label-1");
	}

	@Test
	void aLinearFailureAfterTheLaunchIsANoteNotAnUndoAndALabelNeverUsedIsLeftAlone() {
		when(triage.find("TES-1")).thenReturn(Optional.of(row("approved", READY_ONE, null)));
		when(linear.workflowStateId(anyString(), anyString())).thenThrow(new LinearApiClient.LinearApiException("no started state", false));

		actions.launched(new TicketLaunched(UUID.randomUUID(), "TES-1", "auto", UUID.randomUUID()));

		verify(triage).setNote(eq("TES-1"), org.mockito.ArgumentMatchers.contains("Linear was not updated"));
		verify(linear, never()).removeLabel(anyString(), anyString());
	}

	@Test
	void assignOnStartCanBeSwitchedOff() {
		AutoConfig d = AutoConfig.defaults();
		config = new AutoConfig("approve", d.filters(), 10, d.rubric(), 0.75, d.router(), d.session(),
				new AutoConfig.Linear("needs-info", false, "started", null), d.limits());
		when(triage.find("TES-1")).thenReturn(Optional.of(row("approved", READY_ONE, null)));
		when(linear.workflowStateId(anyString(), anyString())).thenReturn("s");

		actions.launched(new TicketLaunched(UUID.randomUUID(), "TES-1", "auto", UUID.randomUUID()));

		verify(linear).updateIssue("issue-1", "s", null);
		verify(linear, never()).viewerId();
	}
}
