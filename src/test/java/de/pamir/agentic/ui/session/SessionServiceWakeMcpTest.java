package de.pamir.agentic.ui.session;

import de.pamir.agentic.ui.config.AppProperties;
import de.pamir.agentic.ui.config.SettingsService;
import de.pamir.agentic.ui.journal.JournalPublisher;
import de.pamir.agentic.ui.process.SidecarManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The per-session MCP file carries the dashboard bearer token, which rotates on every backend restart (unless ARTUS_TOKEN is pinned).
 * A parked or crashed session that wakes after a restart must get the live token, or its memory / review / orchestration tools 401
 * and the agent reports the server as "disconnected" (seen live: a developer could not call request_review).
 */
class SessionServiceWakeMcpTest {

	@TempDir
	Path worktreeRoot;

	private final ObjectMapper mapper = new JsonMapper();

	private SessionService service(SessionConfigFactory factory) {
		AppProperties props = new AppProperties(worktreeRoot.toString(), worktreeRoot.toString(), "/skills",
				"/memory", 1, "newtoken", "", "", "logs", 30, 65536, 1048576, Map.of());
		return new SessionService(props, new SettingsService(null, null, null), null, null, null, null, mock(SidecarManager.class), null,
				mock(JournalPublisher.class), mapper, event -> { }, factory, null, null, null, null, null);
	}

	private SessionEntity sessionWithStaleToken(UUID id) {
		ObjectNode mcp = mapper.createObjectNode();
		mcp.putObject("memory").put("type", "http").put("url", "http://127.0.0.1:8080/api/mcp/memory")
				.putObject("headers").put("Authorization", "Bearer oldtoken");
		return SessionEntity.builder().id(id).name("s").provider("claude").repoPath("/r").branch("b").baseBranch("main")
				.worktreePath("/wt").state(SessionState.STARTING).kind("user").mcpConfig(mcp).build();
	}

	private SessionConfigFactory factoryRestampingTo(String token) {
		SessionConfigFactory factory = mock(SessionConfigFactory.class);
		when(factory.extraSystemPrompt(any())).thenReturn("");
		when(factory.refreshManagedMcp(any())).thenAnswer(i -> {
			ObjectNode fresh = (ObjectNode) ((JsonNode) i.getArgument(0)).deepCopy();
			((ObjectNode) fresh.get("memory").get("headers")).put("Authorization", "Bearer " + token);
			return fresh;
		});
		when(factory.expandSecrets(any())).thenAnswer(i -> i.getArgument(0));
		return factory;
	}

	@Test
	void wakingASessionRewritesItsMcpFileWithTheLiveToken() throws Exception {
		UUID id = UUID.randomUUID();
		Path file = Files.createDirectories(worktreeRoot.resolve(".mcp")).resolve(id + ".json");
		Files.writeString(file, "{\"memory\":{\"headers\":{\"Authorization\":\"Bearer oldtoken\"}}}");

		service(factoryRestampingTo("newtoken")).spawn(sessionWithStaleToken(id), true);

		assertThat(Files.readString(file)).contains("Bearer newtoken").doesNotContain("oldtoken");
	}

	@Test
	void aFirstSpawnLeavesTheFileToCreationWhichAlreadyWroteIt() throws Exception {
		UUID id = UUID.randomUUID();
		Path file = Files.createDirectories(worktreeRoot.resolve(".mcp")).resolve(id + ".json");
		Files.writeString(file, "as written by create");

		service(factoryRestampingTo("newtoken")).spawn(sessionWithStaleToken(id), false);

		assertThat(Files.readString(file)).isEqualTo("as written by create");
	}

	@Test
	void onlyReviewLoopReviewersStartHidden() {
		SessionEntity.Builder base = SessionEntity.builder().id(UUID.randomUUID()).name("s").provider("claude").repoPath("/r").branch("b")
				.baseBranch("main").worktreePath("/wt").state(SessionState.CREATING).kind("user");

		assertThat(SessionService.startsHidden(base.reviewOf(UUID.randomUUID()).build())).isTrue();
		assertThat(SessionService.startsHidden(base.reviewOf(null).build())).isFalse();
		assertThat(SessionService.startsHidden(base.reviewOf(null).parentSessionId(UUID.randomUUID()).build())).isFalse(); // a child is work the user follows
	}
}
