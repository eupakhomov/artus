package de.pamir.agentic.ui.auto;

import de.pamir.agentic.ui.config.SettingsRepository;
import de.pamir.agentic.ui.docker.DockerSettings;
import de.pamir.agentic.ui.docker.DockerSettingsService;
import de.pamir.agentic.ui.integration.LinearApiClient;
import de.pamir.agentic.ui.tools.ToolCatalogService;
import de.pamir.agentic.ui.tools.ToolEntry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Phase 29: what saving the auto-mode settings accepts, and why auto mode cannot run in this environment. */
class AutoSettingsServiceTest {

	private final ObjectMapper mapper = new JsonMapper();
	private SettingsRepository repo;
	private DockerSettingsService docker;
	private ToolCatalogService tools;
	private LinearApiClient linear;
	private AutoSettingsService service;

	@BeforeEach
	void setUp() {
		repo = mock(SettingsRepository.class);
		docker = mock(DockerSettingsService.class);
		tools = mock(ToolCatalogService.class);
		linear = mock(LinearApiClient.class);
		service = new AutoSettingsService(repo, mapper, docker, tools, linear);
		when(repo.get(anyString())).thenReturn(Optional.empty());
		when(docker.current()).thenReturn(DockerSettings.defaults());
		when(linear.configured()).thenReturn(true);
		when(tools.entries()).thenReturn(List.of(new ToolEntry("bigquery", "mcp", "", mapper.createObjectNode().put("url", "http://127.0.0.1:8123/mcp"), null,
				false, null, null, false)));
		when(tools.dockerIncompatible(any())).thenReturn(List.of());
	}

	private JsonNode patch(String json) {
		return mapper.readTree(json);
	}

	private static final String SHADOW = "{\"mode\":\"shadow\",\"filters\":[{\"team\":\"PAY\",\"labels\":[\"artus\"]}],\"router\":{\"model\":\"standard\",\"effort\":\"high\",\"tools\":[\"bigquery\"]}}";

	@Test
	void shadowModeIsSavedWithItsFiltersAndTools() {
		AutoSettingsService.View view = service.patch(patch(SHADOW));

		assertThat(view.config().mode()).isEqualTo("shadow");
		assertThat(view.config().filters().get(0).states()).containsExactly("unstarted", "backlog");
		assertThat(view.problems()).isEmpty();
		ArgumentCaptor<String> stored = ArgumentCaptor.forClass(String.class);
		verify(repo).set(eq("auto.config"), stored.capture());
		assertThat(stored.getValue()).contains("\"shadow\"").contains("bigquery");
	}

	@Test
	void changingTheModePublishesAnEventAndKeepingItDoesNot() {
		var events = mock(org.springframework.context.ApplicationEventPublisher.class);
		service.setEvents(events);

		service.patch(patch(SHADOW)); // off -> shadow
		verify(events).publishEvent(new AutoModeChanged("off", "shadow"));

		String stored = mapper.writeValueAsString(service.current());
		when(repo.get("auto.config")).thenReturn(Optional.of(stored));
		org.mockito.Mockito.clearInvocations(events);
		service.patch(patch("{\"pollMinutes\":15}"));
		verify(events, never()).publishEvent(any(AutoModeChanged.class));
	}

	@Test
	void aSelectedToolWhoseBridgeIsDownIsAProblemAndBlocksSaving() {
		when(tools.bridgeProblem("bigquery")).thenReturn("tool 'bigquery': its bridge failed (exited) — restart it in Settings → Tools");

		assertThatThrownBy(() -> service.patch(patch(SHADOW))).hasMessageContaining("its bridge failed");
		verify(repo, never()).set(anyString(), anyString());
	}

	@Test
	void approveAndAutoAreSavedAndAnUnknownModeIsRefused() {
		assertThat(service.patch(patch(SHADOW.replace("shadow", "auto"))).config().mode()).isEqualTo("auto");
		assertThatThrownBy(() -> service.patch(patch(SHADOW.replace("shadow", "bogus")))).hasMessageContaining("mode");

		assertThat(service.patch(patch(SHADOW.replace("shadow", "approve"))).config().mode()).isEqualTo("approve");
		verify(repo, org.mockito.Mockito.times(2)).set(eq("auto.config"), anyString());
	}

	@Test
	void aConfigStoredBeforeMaxRoutersExistedStillLoadsAndRoutersFollowMaxInFlight() {
		when(repo.get("auto.config")).thenReturn(Optional.of("{\"mode\":\"shadow\",\"filters\":[{\"team\":\"PAY\",\"labels\":[\"a\"],\"states\":[\"backlog\"]}],"
				+ "\"pollMinutes\":10,\"rubric\":\"\",\"confidence\":0.75,\"router\":{\"model\":\"standard\",\"effort\":\"high\",\"tools\":[]},"
				+ "\"session\":{\"permissionMode\":\"bypassPermissions\",\"tools\":[]},\"linear\":{\"needsInfoLabel\":\"needs-info\",\"assignOnStart\":true,\"startedState\":\"started\"},"
				+ "\"limits\":{\"maxInFlight\":3,\"dailyBudgetUsd\":60.0,\"reserveSlots\":1,\"queueLimit\":3}}"));

		AutoConfig c = service.current();

		assertThat(c.mode()).isEqualTo("shadow");
		assertThat(c.limits().routers()).isEqualTo(3);
		assertThat(c.limits().maxRouters()).isEqualTo(3);
	}

	@Test
	void anEnabledModeIsRefusedWhenItCannotRunHere() {
		when(linear.configured()).thenReturn(false);
		when(docker.backendProblem()).thenReturn("bound to 127.0.0.1");
		assertThatThrownBy(() -> service.patch(patch(SHADOW))).hasMessageContaining("ARTUS_LINEAR_API_KEY").hasMessageContaining("127.0.0.1");

		when(linear.configured()).thenReturn(true);
		when(docker.backendProblem()).thenReturn(null);
		assertThatThrownBy(() -> service.patch(patch(SHADOW.replace("bigquery", "ghost")))).hasMessageContaining("'ghost' is not in the tool catalog");

		when(tools.dockerIncompatible(any())).thenReturn(List.of("bigquery"));
		assertThatThrownBy(() -> service.patch(patch(SHADOW))).hasMessageContaining("not in the Docker image");
	}

	@Test
	void switchingOffNeverNeedsTheEnvironment() {
		when(linear.configured()).thenReturn(false);
		assertThat(service.patch(patch("{\"mode\":\"off\"}")).config().mode()).isEqualTo("off");
	}

	@Test
	void aBrokenStoredValueReadsAsOffInsteadOfTakingThePollerDown() {
		when(repo.get("auto.config")).thenReturn(Optional.of("{not json"));
		assertThat(service.current().mode()).isEqualTo("off");
		when(repo.get("auto.config")).thenReturn(Optional.of("{\"mode\":\"shadow\",\"filters\":[]}")); // valid JSON, invalid config
		assertThat(service.current().mode()).isEqualTo("off");
	}

	@Test
	void aReviewBlockInTheSessionConfigIsValidatedWhenSaved() {
		assertThatThrownBy(() -> service.patch(patch("{\"session\":{\"permissionMode\":\"bypassPermissions\",\"review\":{\"bogus\":true}}}")))
				.hasMessageContaining("bogus");
	}

	@Test
	void aPartialNestedObjectChangesOnlyItsOwnKeys() {
		AutoSettingsService.View view = service.patch(patch("{\"limits\":{\"maxInFlight\":3},\"router\":{\"effort\":\"low\"}}"));

		assertThat(view.config().limits().maxInFlight()).isEqualTo(3);
		assertThat(view.config().limits().dailyBudgetUsd()).isEqualTo(60.0); // untouched
		assertThat(view.config().router().effort()).isEqualTo("low");
		assertThat(view.config().router().model()).isEqualTo("standard");
	}

	@Test
	void aRubricEqualToTheDefaultIsStoredBlankSoItFollowsFutureDefaults() {
		service.patch(patch("{\"rubric\":\"custom rubric\"}"));
		ArgumentCaptor<String> custom = ArgumentCaptor.forClass(String.class);
		verify(repo).set(eq("auto.config"), custom.capture());
		assertThat(custom.getValue()).contains("custom rubric");

		org.mockito.Mockito.clearInvocations(repo);
		service.patch(patch("{\"rubric\":" + mapper.writeValueAsString(AutoConfig.DEFAULT_RUBRIC) + "}"));
		ArgumentCaptor<String> stored = ArgumentCaptor.forClass(String.class);
		verify(repo).set(eq("auto.config"), stored.capture());
		assertThat(mapper.readTree(stored.getValue()).path("rubric").asText()).isEmpty();
	}
}
