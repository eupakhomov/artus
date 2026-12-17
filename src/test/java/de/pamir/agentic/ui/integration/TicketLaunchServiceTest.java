package de.pamir.agentic.ui.integration;

import de.pamir.agentic.ui.config.Settings;
import de.pamir.agentic.ui.config.SettingsRepository;
import de.pamir.agentic.ui.config.SettingsService;
import de.pamir.agentic.ui.git.GitWorktreeService;
import de.pamir.agentic.ui.integration.TicketLaunchRepository.Launch;
import de.pamir.agentic.ui.session.SessionEntity;
import de.pamir.agentic.ui.session.SessionService;
import de.pamir.agentic.ui.session.SystemTurnLane;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Phase 28 track T: the launch queue's state machine (import, cap wait, development vs aggregate, restart recovery). */
class TicketLaunchServiceTest {

	private final ObjectMapper mapper = new ObjectMapper();
	private TicketLaunchRepository repo;
	private TicketImportService imports;
	private SessionService sessionService;
	private GitWorktreeService worktrees;
	private SettingsRepository store;
	private TicketLaunchService service;
	private final UUID sessionId = UUID.randomUUID();

	@BeforeEach
	void setUp() {
		repo = mock(TicketLaunchRepository.class);
		imports = mock(TicketImportService.class);
		sessionService = mock(SessionService.class);
		worktrees = mock(GitWorktreeService.class);
		store = mock(SettingsRepository.class);
		SettingsService settings = mock(SettingsService.class);
		Settings current = mock(Settings.class);
		when(settings.current()).thenReturn(current);
		when(current.ecosystemRoot()).thenReturn("/eco");
		service = new TicketLaunchService(repo, imports, sessionService, worktrees, settings, store, mapper);
		when(repo.transition(any(), anyString(), anyString(), any(), any())).thenReturn(true);
		when(repo.find(any())).thenAnswer(i -> Optional.of(launch(List.of("/eco/orders"), null, null, "{}")));
		when(store.get(anyString())).thenReturn(Optional.empty());
		when(worktrees.repoRootOf(any())).thenAnswer(i -> Optional.of(i.<Path>getArgument(0)));
		when(worktrees.defaultBranch(any())).thenReturn("main");
		SessionEntity created = SessionEntity.builder().id(sessionId).name("ENG-1").provider("claude").repoPath("/eco/orders").branch("b").baseBranch("main")
				.worktreePath("/wt").kind("user").build();
		when(sessionService.create(any())).thenReturn(created);
		when(imports.importTicket(anyString(), any())).thenReturn(new TicketImportService.TicketImportResult("eng-1-fix", "Fix it", "haiku", "ENG-1"));
	}

	private Launch launch(List<String> services, String branch, String prompt, String overridesJson) {
		return new Launch(UUID.randomUUID(), "ENG-1", "Fix it", "ENG", services, null, branch, prompt, null, mapper.readTree(overridesJson), null,
				"queued", null, null, null, Instant.now(), Instant.now());
	}

	@Test
	void aTicketWhoseLaunchIsStillInFlightIsNotQueuedTwice() {
		Launch queued = launch(List.of("/eco/orders"), null, null, "{}");
		when(repo.pending()).thenReturn(List.of(queued));
		Launch other = launch(List.of("/eco/billing"), null, null, "{}");
		when(repo.insert(eq("ENG-2"), any(), any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(other);

		List<Launch> out = service.enqueue(List.of(
				new TicketLaunchService.Item("eng-1", "Fix it", "ENG", List.of("/eco/orders"), null, null, null, null),
				new TicketLaunchService.Item("ENG-2", "Other", "ENG", List.of("/eco/billing"), null, null, null, null)), mapper.createObjectNode(), null);

		assertThat(out).containsExactly(queued, other);
		verify(repo, never()).insert(eq("ENG-1"), any(), any(), any(), any(), any(), any(), any(), any(), any());
	}

	@Test
	void startingATicketAgainClearsItsEarlierFailedLaunchesOnly() {
		Launch failedSame = new Launch(UUID.randomUUID(), "ENG-1", "Fix it", "ENG", List.of("/eco/orders"), null, null, null, null, mapper.readTree("{}"), null,
				"failed", "boom", null, "boom", Instant.now(), Instant.now());
		Launch failedOther = new Launch(UUID.randomUUID(), "ENG-9", "Else", "ENG", List.of("/eco/orders"), null, null, null, null, mapper.readTree("{}"), null,
				"failed", "boom", null, "boom", Instant.now(), Instant.now());
		when(repo.pending()).thenReturn(List.of(failedSame, failedOther));
		when(repo.insert(eq("ENG-1"), any(), any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(launch(List.of("/eco/orders"), null, null, "{}"));

		service.enqueue(List.of(new TicketLaunchService.Item("ENG-1", "Fix it", "ENG", List.of("/eco/orders"), null, null, null, null)), mapper.createObjectNode(), null);

		verify(repo).delete(failedSame.id());
		verify(repo, never()).delete(failedOther.id());
	}

	@Test
	void atTheSessionCapTheLaunchWaitsAndTheRestOfThePassStops() {
		when(sessionService.atSessionLimit()).thenReturn(true);
		Launch l = launch(List.of("/eco/orders"), null, null, "{}");

		assertThat(service.process(l)).isFalse();

		verify(repo).setNote(l.id(), TicketLaunchService.WAITING_FOR_SLOT);
		verify(imports, never()).importTicket(anyString(), any());
		verify(sessionService, never()).create(any());
	}

	@Test
	void aMissingBranchAndPromptAreImportedOnTheBackgroundLaneThenADevelopmentSessionStarts() {
		Launch l = launch(List.of("/eco/orders"), null, null, "{\"review\":{\"self\":{\"enabled\":true}},\"provider\":\"claude\"}");
		Launch filled = new Launch(l.id(), "ENG-1", "Fix it", "ENG", l.servicePaths(), null, "eng-1-fix", "Fix it", "haiku", l.overrides(), null,
				"importing", null, null, null, Instant.now(), Instant.now());
		when(repo.get(l.id())).thenReturn(filled);

		assertThat(service.process(l)).isTrue();

		verify(imports).importTicket("ENG-1", SystemTurnLane.BACKGROUND);
		verify(repo).fill(l.id(), "eng-1-fix", "Fix it", "haiku");
		ArgumentCaptor<SessionService.CreateOptions> opts = ArgumentCaptor.forClass(SessionService.CreateOptions.class);
		verify(sessionService).create(opts.capture());
		SessionService.CreateOptions o = opts.getValue();
		assertThat(o.branch()).isEqualTo("eng-1-fix");
		assertThat(o.baseBranch()).isEqualTo("main");
		assertThat(o.servicePath()).isEqualTo("/eco/orders");
		assertThat(o.overrides().path("ticketRef").asText()).isEqualTo("ENG-1");
		assertThat(o.overrides().path("kickoffPrompt").asText()).isEqualTo("Fix it");
		assertThat(o.overrides().path("model").asText()).isEqualTo("haiku");
		assertThat(o.overrides().path("review").path("self").path("enabled").asBoolean()).isTrue(); // the shared config incl. the review block
		verify(repo).started(l.id(), sessionId);
	}

	@Test
	void aModelPinnedByTheSharedConfigBeatsTheImportsRecommendation() {
		Launch l = launch(List.of("/eco/orders"), "b", "p", "{\"model\":\"opus\"}");
		Launch withModel = new Launch(l.id(), "ENG-1", "t", "ENG", l.servicePaths(), null, "b", "p", "haiku", l.overrides(), null, "starting", null, null, null,
				Instant.now(), Instant.now());
		service.create(withModel);
		ArgumentCaptor<SessionService.CreateOptions> opts = ArgumentCaptor.forClass(SessionService.CreateOptions.class);
		verify(sessionService).create(opts.capture());
		assertThat(opts.getValue().overrides().path("model").asText()).isEqualTo("opus");
	}

	@Test
	void aLaunchThatAlreadyHasBranchAndPromptIsNotImported() {
		Launch l = launch(List.of("/eco/orders"), "my-branch", "my prompt", "{}");
		when(repo.get(l.id())).thenReturn(l);

		service.process(l);

		verify(imports, never()).importTicket(anyString(), any());
		verify(sessionService).create(any());
	}

	@Test
	void anImportFailureMarksTheLaunchFailedWithTheReasonAndTheNextOneStillRuns() {
		when(imports.importTicket(anyString(), any())).thenThrow(new IllegalStateException("Linear down"));
		Launch l = launch(List.of("/eco/orders"), null, null, "{}");
		when(repo.find(l.id())).thenReturn(Optional.of(new Launch(l.id(), "ENG-1", "t", "ENG", l.servicePaths(), null, null, null, null, l.overrides(), null,
				"importing", null, null, null, Instant.now(), Instant.now())));

		assertThat(service.process(l)).isTrue();

		verify(repo).transition(l.id(), "importing", "failed", null, "Linear down");
		verify(sessionService, never()).create(any());
	}

	@Test
	void losingTheRaceForTheLastSlotPutsTheLaunchBackInTheQueue() {
		when(sessionService.create(any())).thenThrow(new de.pamir.agentic.ui.session.SessionLimitException(2));
		Launch l = launch(List.of("/eco/orders"), "b", "p", "{}");
		when(repo.get(l.id())).thenReturn(l);
		when(repo.find(l.id())).thenReturn(Optional.of(new Launch(l.id(), "ENG-1", "t", "ENG", l.servicePaths(), null, "b", "p", null, l.overrides(), null,
				"starting", null, null, null, Instant.now(), Instant.now())));

		assertThat(service.process(l)).isFalse();

		verify(repo).transition(l.id(), "starting", "queued", TicketLaunchService.WAITING_FOR_SLOT, null);
	}

	@Test
	void twoServicesStartAnAggregateOnClaudeWithTheCodexConfigMovedToItsChildren() {
		Launch l = launch(List.of("/eco/orders", "/eco/billing"), "eng-1-fix", "Fix it", "{\"provider\":\"codex\",\"model\":\"gpt-x\",\"effort\":\"minimal\",\"review\":{\"self\":{\"enabled\":true}},\"permissionMode\":\"default\"}");

		service.create(l);

		ArgumentCaptor<SessionService.CreateOptions> opts = ArgumentCaptor.forClass(SessionService.CreateOptions.class);
		verify(sessionService).create(opts.capture());
		SessionService.CreateOptions o = opts.getValue();
		assertThat(o.sessionType()).isEqualTo("aggregate");
		JsonNode ov = o.overrides();
		assertThat(ov.path("provider").asText()).isEqualTo("claude");
		assertThat(ov.has("model")).isFalse();
		assertThat(ov.has("effort")).isFalse(); // a Codex effort value means nothing to the Claude aggregate
		assertThat(ov.path("childConfig").path("effort").asText()).isEqualTo("minimal");
		assertThat(ov.path("childConfig").path("provider").asText()).isEqualTo("codex");
		assertThat(ov.path("childConfig").path("model").asText()).isEqualTo("gpt-x");
		assertThat(ov.path("ecosystemPath").asText()).isEqualTo("/eco");
		assertThat(ov.path("review").path("self").path("enabled").asBoolean()).isTrue();
		assertThat(ov.path("ticketRef").asText()).isEqualTo("ENG-1");
		assertThat(ov.path("kickoffPrompt").asText()).contains("Fix it").contains("/eco/orders, /eco/billing").contains("`eng-1-fix`");
	}

	@Test
	void anAggregatesChildrenBypassPermissionsByDefaultButTheAggregateItselfNeverDoes() {
		service.create(launch(List.of("/eco/orders", "/eco/billing"), "eng-1-fix", "Fix it", "{\"permissionMode\":\"acceptEdits\"}"));

		ArgumentCaptor<SessionService.CreateOptions> opts = ArgumentCaptor.forClass(SessionService.CreateOptions.class);
		verify(sessionService).create(opts.capture());
		JsonNode ov = opts.getValue().overrides();
		assertThat(ov.path("childConfig").path("permissionMode").asText()).isEqualTo("bypassPermissions");
		assertThat(ov.path("permissionMode").asText()).isEqualTo("acceptEdits"); // its own mode is the shared config's
		assertThat(ov.has("childPermissionMode")).isFalse();
	}

	@Test
	void theLaunchDialogsChildPermissionChoiceWinsAndBypassOnTheAggregateBecomesDefault() {
		service.create(launch(List.of("/eco/orders", "/eco/billing"), "eng-1-fix", "Fix it",
				"{\"childPermissionMode\":\"acceptEdits\",\"permissionMode\":\"bypassPermissions\"}"));

		ArgumentCaptor<SessionService.CreateOptions> opts = ArgumentCaptor.forClass(SessionService.CreateOptions.class);
		verify(sessionService).create(opts.capture());
		JsonNode ov = opts.getValue().overrides();
		assertThat(ov.path("childConfig").path("permissionMode").asText()).isEqualTo("acceptEdits");
		assertThat(ov.path("permissionMode").asText()).isEqualTo("default");
		assertThat(ov.has("childPermissionMode")).isFalse();
	}

	@Test
	void aDevelopmentSessionNeverSeesTheChildPermissionChoice() {
		service.create(launch(List.of("/eco/orders"), "eng-1-fix", "Fix it", "{\"childPermissionMode\":\"bypassPermissions\"}"));

		ArgumentCaptor<SessionService.CreateOptions> opts = ArgumentCaptor.forClass(SessionService.CreateOptions.class);
		verify(sessionService).create(opts.capture());
		assertThat(opts.getValue().overrides().has("childPermissionMode")).isFalse();
	}

	@Test
	void sessionNameIsTheTicketIdPlusTheStartOfItsTitleOrBranchSlug() {
		assertThat(TicketLaunchService.sessionName("ENG-1", "Fix login redirect", "x")).isEqualTo("ENG-1 Fix login redirect");
		assertThat(TicketLaunchService.sessionName("ENG-1", "Fix the login redirect that loops forever for SSO users", "x"))
				.isEqualTo("ENG-1 Fix the login redirect that loops");
		assertThat(TicketLaunchService.sessionName("ENG-1", null, "me/ENG-1-fix-login-redirect")).isEqualTo("ENG-1 fix login redirect");
		assertThat(TicketLaunchService.sessionName("ENG-1", " ", null)).isEqualTo("ENG-1");
	}

	@Test
	void withoutAnEcosystemRootTheChosenServicesCommonParentIsUsed() {
		assertThat(TicketLaunchService.commonParent(List.of("/work/eco/orders", "/work/eco/billing"))).isEqualTo("/work/eco");
		assertThat(TicketLaunchService.commonParent(List.of("/work/a/x", "/work/b/y"))).isEqualTo("/work");
		assertThat(TicketLaunchService.commonParent(List.of())).isNull();
	}

	@Test
	void noServicesChosenLetsTheAggregateFindThem() {
		service.create(launch(List.of(), "b", "p", "{}"));
		ArgumentCaptor<SessionService.CreateOptions> opts = ArgumentCaptor.forClass(SessionService.CreateOptions.class);
		verify(sessionService).create(opts.capture());
		assertThat(opts.getValue().sessionType()).isEqualTo("aggregate");
		assertThat(opts.getValue().overrides().path("kickoffPrompt").asText()).contains("list_services");
	}

	@Test
	void afterARestartAnImportIsRedoneAndAHalfStartedSessionIsNotGuessedAt() {
		Launch importing = launch(List.of("/eco/orders"), null, null, "{}");
		Launch starting = launch(List.of("/eco/orders"), "b", "p", "{}");
		when(repo.inState("importing")).thenReturn(List.of(importing));
		when(repo.inState("starting")).thenReturn(List.of(starting));
		when(repo.inState("queued")).thenReturn(List.of());

		service.tick();

		verify(repo).transition(importing.id(), "importing", "queued", null, null);
		verify(repo).transition(eq(starting.id()), eq("starting"), eq("failed"), any(), org.mockito.ArgumentMatchers.contains("restart"));
	}

	@Test
	void theTeamsServicesAreRememberedAfterASuccessfulLaunch() {
		Launch l = launch(List.of("/eco/orders"), "b", "p", "{}");
		when(repo.get(l.id())).thenReturn(l);
		when(store.get("ticket.team-services")).thenReturn(Optional.of("{\"OPS\":[\"/eco/x\"]}"));

		service.process(l);

		ArgumentCaptor<String> json = ArgumentCaptor.forClass(String.class);
		verify(store).set(eq("ticket.team-services"), json.capture());
		assertThat(mapper.readTree(json.getValue()).path("ENG").get(0).asText()).isEqualTo("/eco/orders");
		assertThat(mapper.readTree(json.getValue()).path("OPS").get(0).asText()).isEqualTo("/eco/x"); // the other teams are kept
	}

	// ------------------------------------------------------------------ phase 29: auto-origin launches keep slots free

	private Launch autoLaunch() {
		return new Launch(UUID.randomUUID(), "ENG-1", "Fix it", "ENG", List.of("/eco/orders"), null, "eng-1-fix", "Fix it", null, mapper.readTree("{}"), null,
				"queued", null, null, null, Instant.now(), Instant.now(), "auto", null);
	}

	private void autoLimits(int reserve, int inFlight) {
		de.pamir.agentic.ui.auto.AutoSettingsService auto = mock(de.pamir.agentic.ui.auto.AutoSettingsService.class);
		de.pamir.agentic.ui.auto.AutoConfig d = de.pamir.agentic.ui.auto.AutoConfig.defaults();
		when(auto.current()).thenReturn(new de.pamir.agentic.ui.auto.AutoConfig("approve", d.filters(), 10, d.rubric(), 0.75, d.router(), d.session(),
				d.linear(), new de.pamir.agentic.ui.auto.AutoConfig.Limits(inFlight, 60, reserve, 3, 2)));
		service.setAutoSettings(auto);
		when(sessionService.maxSessions()).thenReturn(4);
	}

	@Test
	void anAutoLaunchWaitsRatherThanTakeTheSlotKeptFreeForInteractiveWork() {
		autoLimits(1, 2);
		when(sessionService.liveSessionCount()).thenReturn(3L); // 3 of 4 live, one reserved: nothing left for auto

		boolean goOn = service.process(autoLaunch());

		assertThat(goOn).isTrue(); // the pass continues: a board launch behind it may still start
		verify(repo).setNote(any(), org.mockito.ArgumentMatchers.contains("keeps 1 session slot(s) free"));
		verify(sessionService, never()).create(any());
		verify(repo, never()).transition(any(), eq("queued"), eq("importing"), any(), any());
	}

	@Test
	void aBoardLaunchIsNotHeldByTheReserveAndAnAutoOneStartsWhenThereIsRoom() {
		autoLimits(1, 2);
		when(sessionService.liveSessionCount()).thenReturn(3L);
		assertThat(service.autoHold(launch(List.of("/eco/orders"), "b", "p", "{}"))).isNull(); // origin board

		when(sessionService.liveSessionCount()).thenReturn(2L);
		when(sessionService.countOpenWithoutPr(any())).thenReturn(0L);
		assertThat(service.autoHold(autoLaunch())).isNull();
	}

	@Test
	void anAutoLaunchWaitsWhileTheInFlightCapOfSessionsWithoutAPullRequestIsReached() {
		autoLimits(0, 2);
		when(sessionService.liveSessionCount()).thenReturn(0L);
		when(sessionService.countOpenWithoutPr(any())).thenReturn(2L);

		assertThat(service.autoHold(autoLaunch())).contains("2 auto session(s) are still open without a pull request");
	}

	@Test
	void theDefinitionOfDoneReachesTheSessionAndALaunchedEventIsPublished() {
		var events = mock(org.springframework.context.ApplicationEventPublisher.class);
		service.setEvents(events);
		autoLimits(0, 5);
		when(sessionService.liveSessionCount()).thenReturn(0L);
		when(sessionService.countOpenWithoutPr(any())).thenReturn(0L);
		Launch l = new Launch(UUID.randomUUID(), "ENG-1", "Fix it", "ENG", List.of("/eco/orders"), null, "eng-1-fix", "Fix it", null, mapper.readTree("{}"), null,
				"queued", null, null, null, Instant.now(), Instant.now(), "auto", mapper.readTree("[{\"item\":\"x\",\"check\":\"y\"}]"));
		when(repo.find(any())).thenReturn(Optional.of(l));
		when(repo.get(any())).thenReturn(l);

		service.process(l);

		ArgumentCaptor<SessionService.CreateOptions> options = ArgumentCaptor.forClass(SessionService.CreateOptions.class);
		verify(sessionService).create(options.capture());
		assertThat(options.getValue().overrides().path("dod").get(0).path("item").asText()).isEqualTo("x");
		ArgumentCaptor<TicketLaunched> event = ArgumentCaptor.forClass(TicketLaunched.class);
		verify(events).publishEvent(event.capture());
		assertThat(event.getValue().origin()).isEqualTo("auto");
		assertThat(event.getValue().sessionId()).isEqualTo(sessionId);
	}
}
