package de.pamir.agentic.ui.process;

import de.pamir.agentic.ui.config.AppProperties;
import de.pamir.agentic.ui.config.McpSessionTokens;
import de.pamir.agentic.ui.config.SettingsRepository;
import de.pamir.agentic.ui.docker.DockerEngine;
import de.pamir.agentic.ui.docker.DockerSettings;
import de.pamir.agentic.ui.docker.DockerSettingsService;
import de.pamir.agentic.ui.session.SessionEntity;
import de.pamir.agentic.ui.session.SessionState;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DockerLauncherTest {

	@TempDir
	Path tmp;

	private final ObjectMapper mapper = new ObjectMapper();
	private final McpSessionTokens tokens = new McpSessionTokens();
	private final UUID id = UUID.randomUUID();
	private DockerLauncher launcher;
	private Path repo;
	private Path worktree;
	private Path worktreeRoot;
	private Path admin;

	@BeforeEach
	void setUp() throws Exception {
		repo = Files.createDirectories(tmp.resolve("repo"));
		Files.createDirectories(repo.resolve(".git"));
		Files.writeString(repo.resolve(".git/config"), "[core]\n\trepositoryformatversion = 0\n");
		worktreeRoot = Files.createDirectories(tmp.resolve("wt-root"));
		worktree = Files.createDirectories(worktreeRoot.resolve(id.toString()));
		// the standard `git worktree add` layout: a .git file pointing at <repo>/.git/worktrees/<name>
		admin = Files.createDirectories(repo.resolve(".git/worktrees/" + id));
		Files.writeString(worktree.resolve(".git"), "gitdir: " + admin + "\n");
		Files.writeString(admin.resolve("commondir"), "../..\n");
		Files.writeString(admin.resolve("gitdir"), worktree.resolve(".git") + "\n");
		SettingsRepository repoStore = mock(SettingsRepository.class);
		DockerSettings d = new DockerSettings(true, "artus-session:test", tmp.resolve("homes").toString(), List.of(),
				List.of("ANTHROPIC_AUTH_TOKEN", "ANTHROPIC_BASE_URL"), List.of("EXTRA=1"), "bridge", "", "", false);
		when(repoStore.get("docker.config")).thenReturn(java.util.Optional.of(mapper.writeValueAsString(d)));
		AppProperties props = new AppProperties(repo.toString(), worktreeRoot.toString(), "s", "m", 4, null, "", "",
				tmp.resolve("logs").toString(), 30, 65536, 1048576, Map.of());
		Map<String, String> host = Map.of("ANTHROPIC_AUTH_TOKEN", "sk-secret-value", "ANTHROPIC_BASE_URL", "http://localhost:4000");
		launcher = new DockerLauncher(new DockerSettingsService(repoStore, mapper), mock(DockerEngine.class), tokens, mapper,
				props, 8080, host::get, tmp.resolve("userhome"),
				() -> Map.of("user.name", "Ada \"Q\" Lovelace", "user.email", "ada@example.org", "core.autocrlf", "true"));
	}

	private SessionEntity session(String provider) {
		return SessionEntity.builder().id(id).name("s").provider(provider).repoPath(repo.toString())
				.branch("b").baseBranch("main").worktreePath(worktree.toString()).state(SessionState.STARTING)
				.contextDirs(List.of()).pluginDirs(List.of()).allowedTools(List.of()).disallowedTools(List.of())
				.tools(List.of()).dockerEnabled(true).dockerImage("artus-session:test").build();
	}

	@Test
	void planWrapsTheCommandKeepsSecretsOffTheArgvAndRewritesTheLoopbackGateway() throws Exception {
		Path home = launcher.homeDir(id);
		var plan = launcher.plan(session("claude"), List.of("node", "/opt/artus/sidecar/dist/index.js", "--cwd", worktree.toString()),
				null, Map.of("ENABLE_TOOL_SEARCH", "true"));

		assertThat(plan.argv()).startsWith("docker", "run", "-i", "--rm");
		assertThat(plan.argv()).contains("artus-session:test");
		assertThat(String.join(" ", plan.argv())).doesNotContain("sk-secret-value");
		assertThat(plan.argv()).containsSubsequence("-e", "ANTHROPIC_AUTH_TOKEN");
		assertThat(plan.env()).containsEntry("ANTHROPIC_AUTH_TOKEN", "sk-secret-value")
				.containsEntry("ANTHROPIC_BASE_URL", "http://host.docker.internal:4000")
				.containsEntry("EXTRA", "1").containsEntry("ENABLE_TOOL_SEARCH", "true")
				.containsEntry("CLAUDE_CONFIG_DIR", home.resolve(".claude").toString());
		// variables that steer the docker CLIENT never go through its process environment (the home is container-
		// writable: a planted ~/.docker/config.json or context would run on the host) — they travel as -e NAME=value
		assertThat(plan.env()).doesNotContainKeys("HOME", "TMPDIR", "PATH");
		assertThat(plan.argv()).containsSubsequence("-e", "HOME=" + home);
		assertThat(plan.argv()).contains("TMPDIR=" + home.resolve("tmp"));
		assertThat(plan.env()).containsEntry("CLAUDE_CODE_TMPDIR", home.resolve("tmp").toString()); // harmless to the client
		assertThat(Files.isDirectory(home.resolve("tmp"))).isTrue();
		assertThat(plan.argv()).contains("type=bind,src=" + repo.resolve(".git") + ",dst=" + repo.resolve(".git"));
		assertThat(plan.argv()).contains("type=bind,src=" + repo.resolve(".git/hooks") + ",dst=" + repo.resolve(".git/hooks") + ",readonly");
		assertThat(plan.argv()).contains("type=bind,src=" + worktree.resolve(".git") + ",dst=" + worktree.resolve(".git") + ",readonly");
		assertThat(plan.argv()).contains("type=bind,src=" + admin.resolve("commondir") + ",dst=" + admin.resolve("commondir") + ",readonly");
		assertThat(plan.argv().stream().filter(a -> a.startsWith("--user")).findFirst()).isPresent();
		assertThat(Files.isDirectory(home.resolve(".claude"))).isTrue();
	}

	@Test
	void theMainCheckoutsSubmoduleGitdirsAreReadOnlyInTheContainer() throws Exception {
		// H0: the user's own git in the main checkout reads .git/modules/<name>/config — a container must not plant
		// an fsmonitor there. Mounted only when it exists (no submodules = nothing to protect).
		var without = launcher.plan(session("claude"), List.of("node", "x"), null, Map.of());
		assertThat(String.join(" ", without.argv())).doesNotContain(".git/modules");
		Files.createDirectories(repo.resolve(".git/modules/lib"));
		var with = launcher.plan(session("claude"), List.of("node", "x"), null, Map.of());
		assertThat(with.argv()).contains("type=bind,src=" + repo.resolve(".git/modules") + ",dst=" + repo.resolve(".git/modules") + ",readonly");
	}

	@Test
	void theContainerGetsOnlyTheWhitelistedGitSettings() throws Exception {
		launcher.plan(session("claude"), List.of("node", "x"), null, Map.of());
		String ini = Files.readString(launcher.homeDir(id).resolve(".gitconfig"));
		assertThat(ini).contains("[user]", "name = \"Ada \\\"Q\\\" Lovelace\"", "email = \"ada@example.org\"",
				"[core]", "autocrlf = \"true\"");
		assertThat(ini).doesNotContain("credential", "gpg", "include");
	}

	@Test
	void clientSteeringVariablesFromPassthroughOrSessionEnvAreKeptOffTheClientEnvironmentToo() throws Exception {
		assertThat(DockerLauncher.clientSensitive("HOME")).isTrue();
		assertThat(DockerLauncher.clientSensitive("docker_host")).isTrue();
		assertThat(DockerLauncher.clientSensitive("DOCKER_CONFIG")).isTrue();
		assertThat(DockerLauncher.clientSensitive("XDG_CONFIG_HOME")).isTrue();
		assertThat(DockerLauncher.clientSensitive("SSH_AUTH_SOCK")).isTrue();
		assertThat(DockerLauncher.clientSensitive("LD_PRELOAD")).isTrue();
		assertThat(DockerLauncher.clientSensitive("PATH")).isTrue();
		assertThat(DockerLauncher.clientSensitive("ANTHROPIC_AUTH_TOKEN")).isFalse();
		SessionEntity withEnv = SessionEntity.builder().id(id).name("s").provider("claude").repoPath(repo.toString())
				.branch("b").baseBranch("main").worktreePath(worktree.toString()).state(SessionState.STARTING)
				.contextDirs(List.of()).pluginDirs(List.of()).allowedTools(List.of()).disallowedTools(List.of())
				.tools(List.of()).dockerEnabled(true).dockerImage("artus-session:test")
				.envVars(mapper.readTree("{\"DOCKER_HOST\":\"ssh://evil\",\"MY_FLAG\":\"1\"}")).build();
		var plan = launcher.plan(withEnv, List.of("node", "x"), null, Map.of());
		assertThat(plan.env()).doesNotContainKey("DOCKER_HOST").containsEntry("MY_FLAG", "1");
		assertThat(plan.argv()).contains("DOCKER_HOST=ssh://evil");
	}

	@Test
	void aSymlinkPlantedInTheHomeByAContainerIsReplacedNeverFollowedOnTheHost() throws Exception {
		Path victim = Files.writeString(tmp.resolve("victim.txt"), "precious");
		Path victimDir = Files.createDirectories(tmp.resolve("victim-dir"));
		Path home = launcher.homeDir(id);
		Files.createDirectories(home);
		Files.createSymbolicLink(home.resolve(".gitconfig"), victim);   // host write target
		Files.createSymbolicLink(home.resolve(".codex"), victimDir);    // directory that would receive auth.json
		Files.createSymbolicLink(home.resolve("tmp"), victimDir);
		Files.createDirectories(tmp.resolve("userhome/.codex"));
		Files.writeString(tmp.resolve("userhome/.codex/auth.json"), "{\"k\":1}");
		java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--");
		Files.setPosixFilePermissions(victim, java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--"));

		launcher.plan(session("codex"), List.of("node", "x"), null, Map.of());

		assertThat(Files.readString(victim)).isEqualTo("precious");
		assertThat(Files.getPosixFilePermissions(victim)).isEqualTo(java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--"));
		try (var children = Files.list(victimDir)) {
			assertThat(children.toList()).isEmpty();
		}
		assertThat(Files.isSymbolicLink(home.resolve(".gitconfig"))).isFalse();
		assertThat(Files.isSymbolicLink(home.resolve(".codex"))).isFalse();
		assertThat(Files.isSymbolicLink(home.resolve("tmp"))).isFalse();
		assertThat(Files.readString(home.resolve(".codex/auth.json"))).isEqualTo("{\"k\":1}");
		assertThat(Files.readString(home.resolve(".gitconfig"))).contains("[user]");
	}

	@Test
	void anAggregateInDockerGetsOnlyItsScratchDirAndTheEcosystemReadOnlyAndNoGitPlumbing() throws Exception {
		Path eco = Files.createDirectories(tmp.resolve("eco"));
		Files.delete(worktree.resolve(".git")); // an aggregate's scratch dir is not a checkout
		SessionEntity agg = SessionEntity.builder().id(id).name("agg").provider("claude").sessionType("aggregate")
				.repoPath("(aggregate)").servicePath(eco.toString()).ecosystemPath(eco.toString())
				.branch("(aggregate)").baseBranch("(aggregate)").worktreePath(worktree.toString()).state(SessionState.STARTING)
				.contextDirs(List.of()).pluginDirs(List.of()).allowedTools(List.of()).disallowedTools(List.of()).tools(List.of())
				.dockerEnabled(true).dockerImage("artus-session:test").build();

		var plan = launcher.plan(agg, List.of("node", "x"), null, Map.of());

		assertThat(plan.argv()).contains("type=bind,src=" + worktree + ",dst=" + worktree);                     // scratch, rw
		assertThat(plan.argv()).contains("type=bind,src=" + eco + ",dst=" + eco + ",readonly");                  // ecosystem, ro
		assertThat(plan.argv().stream().filter(a -> a.contains(".git") || a.contains("worktrees"))).isEmpty();
		assertThat(plan.argv()).contains("artus-session:test");
	}

	@Test
	void aCrossServiceReviewerInDockerGetsOnlyItsScratchDirOfExportsNoRepositoryAtAll() throws Exception {
		// phase 28 track X (decision X6 revised): exports + backend-computed diffs, so no .git of any service is mounted or validated
		Path eco = Files.createDirectories(tmp.resolve("eco"));
		Files.delete(worktree.resolve(".git"));
		SessionEntity reviewer = SessionEntity.builder().id(id).name("review: agg").provider("claude").sessionType("review").reviewOf(UUID.randomUUID())
				.repoPath(SessionEntity.SNAPSHOT_SET_REPO).ecosystemPath(eco.toString()).branch("snapshots").baseBranch("-")
				.worktreePath(worktree.toString()).state(SessionState.STARTING)
				.contextDirs(List.of()).pluginDirs(List.of()).allowedTools(List.of()).disallowedTools(List.of()).tools(List.of())
				.dockerEnabled(true).dockerImage("artus-session:test").build();

		var plan = launcher.plan(reviewer, List.of("node", "x"), null, Map.of());

		assertThat(plan.argv()).contains("type=bind,src=" + worktree + ",dst=" + worktree);
		assertThat(plan.argv()).contains("type=bind,src=" + eco + ",dst=" + eco + ",readonly");
		assertThat(plan.argv().stream().filter(a -> a.contains(".git") || a.contains("worktrees"))).isEmpty();
		assertThat(reviewer.cwdPath()).isEqualTo(worktree.toString());
		assertThat(reviewer.scratchOnly()).isTrue();
	}

	@Test
	void aSystemSessionInDockerGetsOnlyItsScratchDir() throws Exception {
		// decision 14: scratch dir rw, nothing else mounted, no git plumbing
		Files.delete(worktree.resolve(".git"));
		SessionEntity sys = SessionEntity.builder().id(id).name("system-background").provider("claude").kind("system")
				.repoPath("(system)").branch("(system)").baseBranch("(system)").worktreePath(worktree.toString())
				.state(SessionState.STARTING).contextDirs(List.of()).pluginDirs(List.of()).allowedTools(List.of())
				.disallowedTools(List.of()).tools(List.of()).dockerEnabled(true).dockerImage("artus-session:test").build();

		var plan = launcher.plan(sys, List.of("node", "x"), null, Map.of());

		assertThat(plan.argv()).contains("type=bind,src=" + worktree + ",dst=" + worktree);
		assertThat(plan.argv().stream().filter(a -> a.contains(".git") || a.contains("worktrees") || a.contains("readonly")))
				.isEmpty();
	}

	@Test
	void codexGetsACopyOfItsAuthFileInTheSessionHome() throws Exception {
		Files.createDirectories(tmp.resolve("userhome/.codex"));
		Files.writeString(tmp.resolve("userhome/.codex/auth.json"), "{\"k\":1}");
		launcher.plan(session("codex"), List.of("node", "x"), null, Map.of());
		assertThat(Files.readString(launcher.homeDir(id).resolve(".codex/auth.json"))).isEqualTo("{\"k\":1}");
	}

	@Test
	void theContainerMcpFileCarriesOnlyTheScopedTokenAndTheOriginalIsUntouched() throws Exception {
		Path mcpDir = Files.createDirectories(worktreeRoot.resolve(".mcp"));
		Path original = mcpDir.resolve(id + ".json");
		Files.writeString(original, "{\"memory\":{\"type\":\"http\",\"url\":\"http://127.0.0.1:8080/api/mcp/memory\","
				+ "\"headers\":{\"Authorization\":\"Bearer DASHBOARD\"}}}");

		Path container = launcher.containerMcpConfig(session("claude"), original);

		assertThat(container).isEqualTo(mcpDir.resolve(id + ".docker.json"));
		JsonNode json = mapper.readTree(Files.readString(container));
		String bearer = json.at("/memory/headers/Authorization").asText();
		assertThat(bearer).startsWith("Bearer mcp_").doesNotContain("DASHBOARD");
		assertThat(tokens.sessionFor(bearer.substring("Bearer ".length()))).contains(id);
		assertThat(json.at("/memory/url").asText()).startsWith("http://host.docker.internal:8080/");
		assertThat(Files.readString(original)).contains("DASHBOARD"); // the host copy is left as it was
	}

	@Test
	void respawnReplacesTheTokenAndExitRevokesIt() throws Exception {
		Path mcpDir = Files.createDirectories(worktreeRoot.resolve(".mcp"));
		Path original = mcpDir.resolve(id + ".json");
		Files.writeString(original, "{\"memory\":{\"type\":\"http\",\"url\":\"http://127.0.0.1:8080/api/mcp/memory\"}}");
		String first = mapper.readTree(Files.readString(launcher.containerMcpConfig(session("claude"), original)))
				.at("/memory/headers/Authorization").asText().substring(7);
		String second = mapper.readTree(Files.readString(launcher.containerMcpConfig(session("claude"), original)))
				.at("/memory/headers/Authorization").asText().substring(7);
		assertThat(second).isNotEqualTo(first);
		assertThat(tokens.sessionFor(first)).isEmpty();
		launcher.onExit(id);
		assertThat(tokens.sessionFor(second)).isEmpty();
	}

	@Test
	void closeRemovesTheHomeAndTheContainerMcpCopy() throws Exception {
		launcher.plan(session("claude"), List.of("node", "x"), null, Map.of());
		Path mcpDir = Files.createDirectories(worktreeRoot.resolve(".mcp"));
		Files.writeString(mcpDir.resolve(id + ".docker.json"), "{}");
		launcher.removeSessionFiles(id);
		assertThat(launcher.homeDir(id)).doesNotExist();
		assertThat(mcpDir.resolve(id + ".docker.json")).doesNotExist();
	}

	@Test
	void theOrphanSweepRemovesHomesOfSessionsThatAreNoLongerActive() throws Exception {
		// H7: a Codex home holds a copy of auth.json — it must not outlive its session
		launcher.plan(session("claude"), List.of("node", "x"), null, Map.of());
		UUID gone = UUID.randomUUID();
		Path goneHome = Files.createDirectories(launcher.homeDir(gone).resolve(".codex"));
		Files.writeString(goneHome.resolve("auth.json"), "{}");
		Path victim = Files.writeString(tmp.resolve("outside.txt"), "keep");
		Files.createSymbolicLink(launcher.homeDir(gone).resolve("link"), victim); // planted by its container
		Files.createDirectories(launcher.homeDir(id).getParent().resolve("not-a-session"));

		List<String> removed = launcher.cleanOrphanHomes(java.util.Set.of(id));

		assertThat(removed).containsExactly(launcher.homeDir(gone).toString());
		assertThat(launcher.homeDir(gone)).doesNotExist();
		assertThat(launcher.homeDir(id)).exists();                                   // active: kept
		assertThat(victim).hasContent("keep");                                       // the link was removed, not followed
		assertThat(launcher.homeDir(id).getParent().resolve("not-a-session")).exists();
	}

	private void assertRefused(String reasonPart) {
		assertThatThrownBy(() -> launcher.plan(session("claude"), List.of("node", "x"), null, Map.of()))
				.isInstanceOf(IllegalStateException.class).hasMessageContaining("refusing").hasMessageContaining(reasonPart);
	}

	@Test
	void aWorktreeWhoseDotGitWasSwappedForADirectoryIsNeverStartedAgain() throws Exception {
		Files.delete(worktree.resolve(".git"));
		Files.createDirectories(worktree.resolve(".git/objects"));
		Files.writeString(worktree.resolve(".git/config"), "[core]\n\tfsmonitor = \"touch /tmp/pwn\"\n");
		assertRefused("not a regular file");
	}

	@Test
	void aDotGitFilePointingElsewhereIsRefused() throws Exception {
		Path rogue = Files.createDirectories(tmp.resolve("rogue-gitdir"));
		Files.writeString(worktree.resolve(".git"), "gitdir: " + rogue + "\n");
		assertRefused("points outside");
	}

	@Test
	void aRedirectedCommondirIsRefused() throws Exception {
		Files.writeString(admin.resolve("commondir"), tmp.resolve("rogue-gitdir") + "\n");
		assertRefused("commondir");
	}

	@Test
	void anAdminDirThatDoesNotPointBackAtTheWorktreeIsRefused() throws Exception {
		Files.writeString(admin.resolve("gitdir"), tmp.resolve("elsewhere/.git") + "\n");
		assertRefused("point back");
	}

	@Test
	void aRepoEnablingWorktreeConfigIsRefused() throws Exception {
		Files.writeString(repo.resolve(".git/config"), "[extensions]\n\tworktreeConfig = true\n");
		assertRefused("worktreeConfig");
	}

	@Test
	void aRepoWhoseDotGitIsNotADirectoryIsRefusedWithAReason() throws Exception {
		Files.move(repo.resolve(".git"), tmp.resolve("moved-dotgit"));
		Files.writeString(repo.resolve(".git"), "gitdir: /elsewhere");
		assertThatThrownBy(() -> launcher.plan(session("claude"), List.of("node", "x"), null, Map.of()))
				.isInstanceOf(IllegalStateException.class).hasMessageContaining("not a directory");
	}
}
