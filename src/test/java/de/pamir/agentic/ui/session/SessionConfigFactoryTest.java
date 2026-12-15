package de.pamir.agentic.ui.session;

import de.pamir.agentic.ui.config.AppProperties;
import de.pamir.agentic.ui.config.Settings;
import de.pamir.agentic.ui.config.SettingsService;
import de.pamir.agentic.ui.git.GitWorktreeService;
import de.pamir.agentic.ui.integration.CodegraphService;
import de.pamir.agentic.ui.integration.GraphifyService;
import de.pamir.agentic.ui.integration.SerenaService;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Exercises SessionConfigFactory's config-merge helpers directly. These only touch the
 * {@code props}/{@code settings}/{@code mapper} fields (never templates/episodes), so a plain
 * constructor call with nulls for the rest — and a hand-written SettingsService subclass instead
 * of a mocking framework — is a real unit, not an integration test. See
 * docs/plan/phase-9-production-hardening.md T1/S1.
 */
class SessionConfigFactoryTest {

	private final ObjectMapper mapper = new JsonMapper();

	private static SettingsService fakeSettings(boolean linearOAuth, boolean memoryEnabled,
												 boolean serviceDiscoveryEnabled) {
		// prepare() evaluates several of these eagerly as fallback-argument expressions even when
		// the config already supplies its own value — never actually used in that case, but Java
		// evaluates method arguments before the callee can short-circuit, so current() must not
		// touch the (null in these tests) SettingsRepository regardless — overriding current() to
		// return a fixed snapshot sidesteps that entirely.
		Settings fixed = new Settings(linearOAuth, "", "", "", true, true, 180, "", "", false, true, 60, "claude", "", "",
				memoryEnabled, false, "cheap", 5, 0, true, serviceDiscoveryEnabled, 14, "cheap", 70, "", "uv", "", "", "none", "");
		return new SettingsService(null, null, null) {
			@Override
			public Settings current() {
				return fixed;
			}
		};
	}

	/** Same fixed-snapshot fake, with the phase-13 code-intelligence selector set (docs/plan/phase-13-graphify.md decision 1). */
	private static SettingsService fakeSettingsWithCodeIntel(String codeIntel) {
		Settings fixed = new Settings(false, "", "", "", true, true, 180, "", "", false, true, 60, "claude", "", "",
				false, false, "cheap", 5, 0, true, false, 14, "cheap", 70, "", "uv", "", "", codeIntel, "");
		return new SettingsService(null, null, null) {
			@Override
			public Settings current() {
				return fixed;
			}
		};
	}

	private SessionConfigFactory factoryWith(AppProperties props, SettingsService settings) {
		return new SessionConfigFactory(props, settings, null, mapper, null, 8080, null, null, null, null, null);
	}

	/** A {@link GitWorktreeService} whose git-touching methods are stubbed — see docs/plan/phase-11-monorepo.md Step 3. */
	private static GitWorktreeService fakeWorktrees(Map<String, Path> repoRootByServicePath,
													  List<GitWorktreeService.ServiceInfo> knownServices) {
		return new GitWorktreeService(null) {
			@Override
			public Optional<Path> repoRootOf(Path servicePath) {
				return Optional.ofNullable(repoRootByServicePath.get(servicePath.toString()));
			}

			@Override
			public List<GitWorktreeService.ServiceInfo> findServices(Path ecosystemRoot, List<String> fallbackGlobs,
																	   boolean monorepoDetectionEnabled) {
				return knownServices;
			}
		};
	}

	/** A fixed, non-file-backed ProviderCatalog — see {@link ProviderCatalog#fixedForTest}. */
	private static ProviderCatalog fakeCatalog(Map<String, ProviderCapabilities> byProvider) {
		return ProviderCatalog.fixedForTest(byProvider);
	}

	private static ProviderCapabilities fullCapabilities() {
		return new ProviderCapabilities(List.of("default", "acceptEdits", "plan", "bypassPermissions"),
				true, true, true, true, true, true, true, true, true, true, true, List.of(), true, true, true,
				"claude-code");
	}

	private static AppProperties propsWithLinearKey(String linearApiKey, String authToken) {
		return new AppProperties("/repo", "/worktrees", "/skills", "/memory", 4, authToken,
				linearApiKey, "", "logs", 30, 65536, 1048576, Map.of());
	}

	// --- withDefaultLinearMcp ---

	@Test
	void withDefaultLinearMcpAddsALinearEntryWhenAnApiKeyIsConfigured() {
		SessionConfigFactory factory = factoryWith(propsWithLinearKey("lin_api_key", "authtoken"), fakeSettings(false, true, false));

		JsonNode result = factory.withDefaultLinearMcp(null);

		assertThat(result.path("linear").path("type").asText()).isEqualTo("http");
		assertThat(result.path("linear").path("headers").path("Authorization").asText()).isEqualTo("Bearer lin_api_key");
	}

	@Test
	void withDefaultLinearMcpLeavesAnExistingLinearEntryUntouched() {
		SessionConfigFactory factory = factoryWith(propsWithLinearKey("lin_api_key", "authtoken"), fakeSettings(false, true, false));
		ObjectNode existing = mapper.createObjectNode();
		existing.putObject("linear").put("type", "stdio").put("command", "custom");

		JsonNode result = factory.withDefaultLinearMcp(existing);

		assertThat(result.path("linear").path("type").asText()).isEqualTo("stdio");
	}

	@Test
	void withDefaultLinearMcpMergesAlongsideOtherConfiguredServers() {
		SessionConfigFactory factory = factoryWith(propsWithLinearKey("lin_api_key", "authtoken"), fakeSettings(false, true, false));
		ObjectNode existing = mapper.createObjectNode();
		existing.putObject("github").put("type", "http");

		JsonNode result = factory.withDefaultLinearMcp(existing);

		assertThat(result.has("github")).isTrue();
		assertThat(result.has("linear")).isTrue();
	}

	@Test
	void withDefaultLinearMcpIsANoOpWhenNeitherApiKeyNorOAuthIsConfigured() {
		SessionConfigFactory factory = factoryWith(propsWithLinearKey("", "authtoken"), fakeSettings(false, true, false));

		assertThat(factory.withDefaultLinearMcp(null)).isNull();
	}

	// --- withDefaultMemoryMcp ---

	@Test
	void withDefaultMemoryMcpAddsAMemoryEntryPointingAtThisBackend() {
		SessionConfigFactory factory = factoryWith(propsWithLinearKey("", "authtoken"), fakeSettings(false, true, false));

		JsonNode result = factory.withDefaultMemoryMcp(null);

		assertThat(result.path("memory").path("url").asText()).isEqualTo("http://127.0.0.1:8080/api/mcp/memory");
		assertThat(result.path("memory").path("headers").path("Authorization").asText()).isEqualTo("Bearer authtoken");
	}

	private ObjectNode mcpWith(String name, String url, String token) {
		ObjectNode root = mapper.createObjectNode();
		ObjectNode server = root.putObject(name).put("type", "http").put("url", url);
		server.putObject("headers").put("Authorization", "Bearer " + token);
		return root;
	}

	@Test
	void refreshManagedMcpRestampsTheCurrentTokenOnAStaleMemoryEntry() {
		SessionConfigFactory factory = factoryWith(propsWithLinearKey("", "newtoken"), fakeSettings(false, true, false));
		ObjectNode stale = mcpWith("memory", "http://127.0.0.1:8080/api/mcp/memory", "oldtoken");
		stale.setAll(mcpWith("other", "http://example.test/mcp", "keepme"));

		JsonNode result = factory.refreshManagedMcp(stale);

		assertThat(result.path("memory").path("headers").path("Authorization").asText()).isEqualTo("Bearer newtoken");
		assertThat(result.path("other").path("headers").path("Authorization").asText()).isEqualTo("Bearer keepme");
		assertThat(stale.path("memory").path("headers").path("Authorization").asText()).isEqualTo("Bearer oldtoken");
	}

	@Test
	void refreshManagedMcpLeavesAUserAuthoredMemoryEntryAlone() {
		SessionConfigFactory factory = factoryWith(propsWithLinearKey("", "newtoken"), fakeSettings(false, true, false));
		ObjectNode custom = mcpWith("memory", "http://other-host:9000/mcp", "theirs");

		assertThat(factory.refreshManagedMcp(custom)).isEqualTo(custom);
		assertThat(factory.refreshManagedMcp(null)).isNull();
	}

	@Test
	void configOverridesFromDropsTheManagedMemoryEntryButKeepsOtherServers() {
		SessionConfigFactory factory = factoryWith(propsWithLinearKey("", "newtoken"), fakeSettings(false, true, false));
		ObjectNode mcp = mcpWith("memory", "http://127.0.0.1:8080/api/mcp/memory", "oldtoken");
		mcp.setAll(mcpWith("custom", "http://example.test/mcp", "keepme"));
		SessionEntity source = SessionEntity.builder().id(UUID.randomUUID()).name("s").provider("claude")
				.repoPath("/r").branch("b").baseBranch("main").worktreePath("/wt").state(SessionState.IDLE)
				.permissionMode("default").allowedTools(List.of()).disallowedTools(List.of()).mcpConfig(mcp).build();

		JsonNode carried = factory.configOverridesFrom(source).get("mcpConfig");

		assertThat(carried.has("memory")).isFalse();
		assertThat(carried.has("custom")).isTrue();
	}

	@Test
	void configOverridesFromOmitsMcpConfigWhenOnlyTheManagedMemoryEntryWasThere() {
		SessionConfigFactory factory = factoryWith(propsWithLinearKey("", "newtoken"), fakeSettings(false, true, false));
		SessionEntity source = SessionEntity.builder().id(UUID.randomUUID()).name("s").provider("claude")
				.repoPath("/r").branch("b").baseBranch("main").worktreePath("/wt").state(SessionState.IDLE)
				.permissionMode("default").allowedTools(List.of()).disallowedTools(List.of())
				.mcpConfig(mcpWith("memory", "http://127.0.0.1:8080/api/mcp/memory", "oldtoken")).build();

		assertThat(factory.configOverridesFrom(source).has("mcpConfig")).isFalse();
	}

	@Test
	void withDefaultMemoryMcpIsANoOpWhenBothMemoryAndDiscoveryAreDisabled() {
		SessionConfigFactory factory = factoryWith(propsWithLinearKey("", "authtoken"), fakeSettings(false, false, false));

		assertThat(factory.withDefaultMemoryMcp(null)).isNull();
	}

	@Test
	void withDefaultMemoryMcpAttachesWhenOnlyServiceDiscoveryIsEnabled() {
		SessionConfigFactory factory = factoryWith(propsWithLinearKey("", "authtoken"), fakeSettings(false, false, true));

		assertThat(factory.withDefaultMemoryMcp(null)).isNotNull();
	}

	// --- combineTemplateSources ---

	@Test
	void combineTemplateSourcesAppendsActiveAssetsOfTheRequestedKindAndWarnsOnArchived() {
		SessionConfigFactory factory = factoryWith(propsWithLinearKey("", "authtoken"), fakeSettings(false, true, false));
		List<TemplateRepository.TemplateAsset> assets = List.of(
				new TemplateRepository.TemplateAsset(UUID.randomUUID(), "skill", "Skill A", "/path/a", "ACTIVE"),
				new TemplateRepository.TemplateAsset(UUID.randomUUID(), "skill", "Skill B", "/path/b", "ARCHIVED"),
				new TemplateRepository.TemplateAsset(UUID.randomUUID(), "agent", "Agent C", "/path/c", "ACTIVE"));
		List<String> warnings = new ArrayList<>();

		ArrayNode combined = factory.combineTemplateSources(null, assets, "skill", "dir", warnings);

		assertThat(combined).hasSize(1);
		assertThat(combined.get(0).path("type").asText()).isEqualTo("dir");
		assertThat(combined.get(0).path("ref").asText()).isEqualTo("/path/a");
		assertThat(warnings).hasSize(1);
		assertThat(warnings.get(0)).contains("Skill B").contains("archived");
	}

	@Test
	void combineTemplateSourcesKeepsExistingFreeformEntries() {
		SessionConfigFactory factory = factoryWith(propsWithLinearKey("", "authtoken"), fakeSettings(false, true, false));
		ArrayNode existing = mapper.createArrayNode();
		existing.add(mapper.createObjectNode().put("type", "dir").put("ref", "/free/form"));

		ArrayNode combined = factory.combineTemplateSources(existing, List.of(), "skill", "dir", new ArrayList<>());

		assertThat(combined).hasSize(1);
		assertThat(combined.get(0).path("ref").asText()).isEqualTo("/free/form");
	}

	// --- fillPlaceholders ---

	@Test
	void fillPlaceholdersReplacesKnownTokens() {
		String result = SessionConfigFactory.fillPlaceholders("Hello {{name}}, ticket {{ticket}}",
				Map.of("name", "World", "ticket", "ENG-1"));

		assertThat(result).isEqualTo("Hello World, ticket ENG-1");
	}

	@Test
	void fillPlaceholdersIsANoOpWithoutAPromptOrValues() {
		assertThat(SessionConfigFactory.fillPlaceholders(null, Map.of("a", "b"))).isNull();
		assertThat(SessionConfigFactory.fillPlaceholders("unchanged {{x}}", null)).isEqualTo("unchanged {{x}}");
	}

	// --- prepare() rejects unsupported fields by capability, not by provider name ---
	// See docs/plan/phase-10-review-followups.md R1's DoD: a fabricated provider id (not
	// claude/codex) declaring a field unsupported must still be rejected — proving the
	// rejection path only ever consults ProviderCatalog, never a hardcoded provider string.

	@Test
	void prepareRejectsAFieldTheFabricatedProviderDeclaresUnsupported() {
		AppProperties props = propsWithLinearKey("", "authtoken");
		SessionConfigFactory factory = new SessionConfigFactory(props, fakeSettings(false, false, false),
				null, mapper, null, 8080, fakeCatalog(Map.of("widget", new ProviderCapabilities(
						List.of("default"), true, true, true, true, true, true, true, true, true, true, true,
						List.of("maxTurns"), true, true, true, "claude-code"))), null, null, null, null);
		ObjectNode overrides = mapper.createObjectNode().put("provider", "widget").put("maxTurns", 5);
		SessionService.CreateOptions options = new SessionService.CreateOptions(
				"s", "branch", "main", System.getProperty("user.dir"), null, overrides, Map.of(), false);

		assertThat(org.assertj.core.api.Assertions.catchThrowable(
						() -> factory.prepare(UUID.randomUUID(), java.nio.file.Path.of("/worktree"), options)))
				.isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("widget").hasMessageContaining("maxTurns");
	}

	@Test
	void prepareAcceptsTheSameFieldForAProviderThatSupportsIt() {
		AppProperties props = propsWithLinearKey("", "authtoken");
		SessionConfigFactory factory = new SessionConfigFactory(props, fakeSettings(false, false, false),
				null, mapper, null, 8080, fakeCatalog(Map.of("widget", fullCapabilities())), null, null, null, null);
		ObjectNode overrides = mapper.createObjectNode().put("provider", "widget").put("maxTurns", 5);
		SessionService.CreateOptions options = new SessionService.CreateOptions(
				"s", "branch", "main", System.getProperty("user.dir"), null, overrides, Map.of(), false);

		SessionConfigFactory.Prepared prepared = factory.prepare(UUID.randomUUID(), java.nio.file.Path.of("/worktree"), options);

		assertThat(prepared.entity().maxTurns()).isEqualTo(5);
	}

	@Test
	void prepareDoesNotDuplicateAutoAppendedMemoryToolsAlreadyInACopiedAllowedTools() {
		SessionConfigFactory factory = new SessionConfigFactory(propsWithLinearKey("", "authtoken"),
				fakeSettings(false, true, true), null, mapper, null, 8080,
				fakeCatalog(Map.of("claude", fullCapabilities())), null, null, null, null);
		ObjectNode overrides = mapper.createObjectNode().put("provider", "claude");
		overrides.putArray("allowedTools").add("Bash").add("mcp__memory__memory_search").add("mcp__memory__find_service");
		SessionService.CreateOptions options = new SessionService.CreateOptions(
				"s", "branch", "main", System.getProperty("user.dir"), null, overrides, Map.of(), false);

		SessionConfigFactory.Prepared prepared = factory.prepare(UUID.randomUUID(), java.nio.file.Path.of("/worktree"), options);

		assertThat(prepared.entity().allowedTools()).doesNotHaveDuplicates()
				.contains("Bash", "mcp__memory__memory_search", "mcp__memory__memory_tags", "mcp__memory__find_service");
	}

	// --- prepare() servicePath resolution (docs/plan/phase-11-monorepo.md Step 3) ---

	private static SettingsService fakeSettingsWithEcosystem(String ecosystemRoot) {
		Settings fixed = new Settings(false, "", ecosystemRoot, "packages/*,services/*,apps/*,libs/*", true, true, 180,
				"", "", false, true, 60, "claude", "", "", false, false, "cheap", 5, 0, true, false, 14, "cheap", 70, "", "uv", "", "", "none", "");
		return new SettingsService(null, null, null) {
			@Override
			public Settings current() {
				return fixed;
			}
		};
	}

	@Test
	void prepareResolvesRepoPathFromServicePathAloneViaRepoRootOf() {
		String servicePath = "/repo/packages/foo";
		GitWorktreeService worktrees = fakeWorktrees(Map.of(servicePath, Path.of("/repo")),
				List.of(new GitWorktreeService.ServiceInfo("packages/foo", servicePath, "/repo")));
		SessionConfigFactory factory = new SessionConfigFactory(propsWithLinearKey("", "authtoken"),
				fakeSettingsWithEcosystem("/eco"), null, mapper, null, 8080,
				fakeCatalog(Map.of("claude", fullCapabilities())), worktrees, null, null, null);
		SessionService.CreateOptions options = new SessionService.CreateOptions(
				"s", "branch", "main", null, null, mapper.createObjectNode(), Map.of(), false)
				.withServicePath(servicePath);

		SessionConfigFactory.Prepared prepared = factory.prepare(UUID.randomUUID(), Path.of("/worktree"), options);

		assertThat(prepared.entity().repoPath()).isEqualTo("/repo");
		assertThat(prepared.entity().servicePath()).isEqualTo(servicePath);
	}

	@Test
	void prepareRejectsAServicePathNotInsideAnyGitRepo() {
		GitWorktreeService worktrees = fakeWorktrees(Map.of(), List.of()); // repoRootOf always empty
		SessionConfigFactory factory = new SessionConfigFactory(propsWithLinearKey("", "authtoken"),
				fakeSettings(false, false, false), null, mapper, null, 8080,
				fakeCatalog(Map.of("claude", fullCapabilities())), worktrees, null, null, null);
		SessionService.CreateOptions options = new SessionService.CreateOptions(
				"s", "branch", "main", null, null, mapper.createObjectNode(), Map.of(), false)
				.withServicePath("/not-a-repo/foo");

		assertThat(org.assertj.core.api.Assertions.catchThrowable(
						() -> factory.prepare(UUID.randomUUID(), Path.of("/worktree"), options)))
				.isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("not inside a git repository");
	}

	@Test
	void prepareRejectsAServicePathThatIsNotAKnownService() {
		String servicePath = "/repo/packages/unknown";
		GitWorktreeService worktrees = fakeWorktrees(Map.of(servicePath, Path.of("/repo")), List.of());
		// ecosystemRoot blank (fakeSettings default) -> isKnownService short-circuits to false for
		// anything that isn't the repo root itself, without even calling the (empty) findServices fake.
		SessionConfigFactory factory = new SessionConfigFactory(propsWithLinearKey("", "authtoken"),
				fakeSettings(false, false, false), null, mapper, null, 8080,
				fakeCatalog(Map.of("claude", fullCapabilities())), worktrees, null, null, null);
		SessionService.CreateOptions options = new SessionService.CreateOptions(
				"s", "branch", "main", null, null, mapper.createObjectNode(), Map.of(), false)
				.withServicePath(servicePath);

		assertThat(org.assertj.core.api.Assertions.catchThrowable(
						() -> factory.prepare(UUID.randomUUID(), Path.of("/worktree"), options)))
				.isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("not a known service");
	}

	@Test
	void prepareWithRepoPathAloneLeavesServicePathNullAndOverridesOmitTheKey() {
		String repo = System.getProperty("user.dir");
		SessionConfigFactory factory = new SessionConfigFactory(propsWithLinearKey("", "authtoken"),
				fakeSettings(false, false, false), null, mapper, null, 8080,
				fakeCatalog(Map.of("claude", fullCapabilities())), null, null, null, null);
		SessionService.CreateOptions options = new SessionService.CreateOptions(
				"s", "branch", "main", repo, null, mapper.createObjectNode(), Map.of(), false);

		SessionConfigFactory.Prepared prepared = factory.prepare(UUID.randomUUID(), Path.of("/worktree"), options);

		assertThat(prepared.entity().repoPath()).isEqualTo(repo);
		// resolved accessor falls back to repoPath — byte-identical polyrepo behavior
		assertThat(prepared.entity().servicePath()).isEqualTo(repo);
		assertThat(factory.configOverridesFrom(prepared.entity()).has("servicePath")).isFalse();
	}

	// --- Serena (docs/plan/phase-12-linear-cache-serena-context.md Track B) ---

	/** Sidecar-codex's actual capabilities.json shape — serenaContext "codex", no prompt override. */
	private static ProviderCapabilities codexLikeCapabilities() {
		return new ProviderCapabilities(List.of("default", "bypassPermissions"),
				false, true, false, true, true, false, true, true, false, false, true,
				List.of("allowedTools", "disallowedTools", "thinking", "maxTurns", "fallbackModel"),
				false, false, true, "codex");
	}

	/** Hand-written fake (this file's convention — no mocking framework): overrides the public
	 * accessors {@link SessionConfigFactory} actually calls, sidesteps real process execution. */
	private static SerenaService fakeSerena(boolean configured, String root, String uvCommand, String promptOverride) {
		return new SerenaService(null) {
			@Override
			public boolean configured() {
				return configured;
			}

			@Override
			public String root() {
				return root;
			}

			@Override
			public String uvCommand() {
				return uvCommand;
			}

			@Override
			public String ccSystemPromptOverride() {
				return promptOverride;
			}
		};
	}

	private static List<String> serenaArgs(SessionEntity entity) {
		List<String> args = new ArrayList<>();
		entity.mcpConfig().path("serena").path("args").forEach(n -> args.add(n.asText()));
		return args;
	}

	@Test
	void prepareLayersASerenaMcpEntryWhenEnabledAndConfigured() {
		SerenaService serena = fakeSerena(true, "/mnt/d/projects/serena", "uv", null);
		SessionConfigFactory factory = new SessionConfigFactory(propsWithLinearKey("", "authtoken"),
				fakeSettingsWithCodeIntel("serena"), null, mapper, null, 8080,
				fakeCatalog(Map.of("claude", fullCapabilities())), null, serena, null, null);
		ObjectNode overrides = mapper.createObjectNode().put("codeIntelEnabled", true);
		SessionService.CreateOptions options = new SessionService.CreateOptions(
				"s", "branch", "main", System.getProperty("user.dir"), null, overrides, Map.of(), false);

		SessionConfigFactory.Prepared prepared = factory.prepare(UUID.randomUUID(), Path.of("/worktree"), options);

		assertThat(prepared.entity().codeIntel()).isEqualTo("serena");
		assertThat(prepared.entity().mcpConfig().path("serena").path("command").asText()).isEqualTo("uv");
		assertThat(serenaArgs(prepared.entity())).containsExactly("run", "--directory", "/mnt/d/projects/serena",
				"serena", "start-mcp-server", "--context", "claude-code", "--project", "/worktree",
				"--open-web-dashboard", "false");
	}

	@Test
	void prepareLeavesMcpConfigUnchangedWhenSerenaIsNotEnabled() {
		SerenaService serena = fakeSerena(true, "/mnt/d/projects/serena", "uv", null);
		SessionConfigFactory factory = new SessionConfigFactory(propsWithLinearKey("", "authtoken"),
				fakeSettingsWithCodeIntel("serena"), null, mapper, null, 8080,
				fakeCatalog(Map.of("claude", fullCapabilities())), null, serena, null, null);
		SessionService.CreateOptions options = new SessionService.CreateOptions(
				"s", "branch", "main", System.getProperty("user.dir"), null, mapper.createObjectNode(), Map.of(), false);

		SessionConfigFactory.Prepared prepared = factory.prepare(UUID.randomUUID(), Path.of("/worktree"), options);

		assertThat(prepared.entity().codeIntel()).isNull();
		assertThat(prepared.entity().mcpConfig()).isNull();
	}

	@Test
	void prepareKeepsAnExplicitSerenaMcpEntryUntouched() {
		// deliberately the phase-12 `serenaEnabled` key: templates already in the DB carry it (decision 5)
		SerenaService serena = fakeSerena(true, "/mnt/d/projects/serena", "uv", null);
		SessionConfigFactory factory = new SessionConfigFactory(propsWithLinearKey("", "authtoken"),
				fakeSettingsWithCodeIntel("serena"), null, mapper, null, 8080,
				fakeCatalog(Map.of("claude", fullCapabilities())), null, serena, null, null);
		ObjectNode overrides = mapper.createObjectNode().put("serenaEnabled", true);
		overrides.putObject("mcpConfig").putObject("serena").put("command", "custom-uv");
		SessionService.CreateOptions options = new SessionService.CreateOptions(
				"s", "branch", "main", System.getProperty("user.dir"), null, overrides, Map.of(), false);

		SessionConfigFactory.Prepared prepared = factory.prepare(UUID.randomUUID(), Path.of("/worktree"), options);

		assertThat(prepared.entity().mcpConfig().path("serena").path("command").asText()).isEqualTo("custom-uv");
	}

	@Test
	void prepareUsesTheProvidersDeclaredSerenaContext() {
		SerenaService serena = fakeSerena(true, "/mnt/d/projects/serena", "uv", null);
		SessionConfigFactory factory = new SessionConfigFactory(propsWithLinearKey("", "authtoken"),
				fakeSettingsWithCodeIntel("serena"), null, mapper, null, 8080,
				fakeCatalog(Map.of("codex", codexLikeCapabilities())), null, serena, null, null);
		ObjectNode overrides = mapper.createObjectNode().put("provider", "codex").put("serenaEnabled", true);
		SessionService.CreateOptions options = new SessionService.CreateOptions(
				"s", "branch", "main", System.getProperty("user.dir"), null, overrides, Map.of(), false);

		SessionConfigFactory.Prepared prepared = factory.prepare(UUID.randomUUID(), Path.of("/worktree"), options);

		assertThat(serenaArgs(prepared.entity())).contains("--context", "codex");
	}

	@Test
	void prepareRejectsSerenaEnabledWhenNotConfigured() {
		SerenaService serena = fakeSerena(false, "", "uv", null);
		SessionConfigFactory factory = new SessionConfigFactory(propsWithLinearKey("", "authtoken"),
				fakeSettingsWithCodeIntel("serena"), null, mapper, null, 8080,
				fakeCatalog(Map.of("claude", fullCapabilities())), null, serena, null, null);
		ObjectNode overrides = mapper.createObjectNode().put("serenaEnabled", true);
		SessionService.CreateOptions options = new SessionService.CreateOptions(
				"s", "branch", "main", System.getProperty("user.dir"), null, overrides, Map.of(), false);

		assertThat(org.assertj.core.api.Assertions.catchThrowable(
						() -> factory.prepare(UUID.randomUUID(), Path.of("/worktree"), options)))
				.isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("Serena");
	}

	@Test
	void extraSystemPromptIncludesSerenaOverrideOnlyForClaudeCodeContext() {
		SerenaService serena = fakeSerena(true, "/mnt/d/projects/serena", "uv", "SERENA OVERRIDE TEXT");
		SessionConfigFactory factory = new SessionConfigFactory(propsWithLinearKey("", "authtoken"),
				fakeSettingsWithCodeIntel("serena"), null, mapper, null, 8080,
				fakeCatalog(Map.of("claude", fullCapabilities(), "codex", codexLikeCapabilities())), null, serena, null, null);
		SessionEntity claudeSession = SessionEntity.builder().id(UUID.randomUUID()).name("s").provider("claude")
				.repoPath("/repo").branch("b").baseBranch("main").worktreePath("/wt")
				.state(SessionState.CREATING).kind("user").codeIntel("serena").build();
		SessionEntity codexSession = claudeSession.toBuilder().provider("codex").build();

		assertThat(factory.extraSystemPrompt(claudeSession)).contains("SERENA OVERRIDE TEXT");
		assertThat(factory.extraSystemPrompt(codexSession)).isNull();
	}

	// --- phase 13: graphify as the selected code-intelligence tool ---

	private static GraphifyService fakeGraphify(boolean configured, String root, String uvCommand) {
		AppProperties props = new AppProperties("/repo", "/home/u/claude-worktrees", "", "", 4, "", "", "", "logs", 30,
				65536, 1048576, Map.of());
		return new GraphifyService(null, props, null, null) {
			@Override
			public boolean configured() {
				return configured;
			}

			@Override
			public String root() {
				return root;
			}

			@Override
			public String uvCommand() {
				return uvCommand;
			}
		};
	}

	private static List<String> graphifyArgs(SessionEntity entity) {
		List<String> args = new ArrayList<>();
		entity.mcpConfig().path("graphify").path("args").forEach(n -> args.add(n.asText()));
		return args;
	}

	private SessionConfigFactory graphifyFactory(String codeIntel, SerenaService serena, GraphifyService graphify) {
		return toolFactory(codeIntel, serena, graphify, fakeCodegraph(false, ""));
	}

	private SessionConfigFactory toolFactory(String codeIntel, SerenaService serena, GraphifyService graphify,
											   CodegraphService codegraph) {
		return new SessionConfigFactory(propsWithLinearKey("", "authtoken"), fakeSettingsWithCodeIntel(codeIntel),
				null, mapper, null, 8080,
				fakeCatalog(Map.of("claude", fullCapabilities(), "codex", codexLikeCapabilities())), null, serena,
				graphify, codegraph);
	}

	private static SessionService.CreateOptions codeIntelOptions(ObjectNode overrides) {
		return new SessionService.CreateOptions("s", "branch", "main", System.getProperty("user.dir"), null,
				overrides, Map.of(), false);
	}

	@Test
	void prepareLayersAGraphifyMcpEntryPointingAtTheSessionsOwnGraphWhenSelected() {
		SessionConfigFactory factory = graphifyFactory("graphify", fakeSerena(true, "/serena", "uv", null),
				fakeGraphify(true, "/mnt/d/projects/graphify", "/opt/uv"));
		UUID id = UUID.fromString("00000000-0000-0000-0000-000000000042");

		SessionConfigFactory.Prepared prepared = factory.prepare(id, Path.of("/worktree"),
				codeIntelOptions(mapper.createObjectNode().put("codeIntelEnabled", true)));

		assertThat(prepared.entity().codeIntel()).isEqualTo("graphify");
		assertThat(prepared.entity().mcpConfig().has("serena")).isFalse();
		assertThat(prepared.entity().mcpConfig().path("graphify").path("command").asText()).isEqualTo("/opt/uv");
		assertThat(prepared.entity().mcpConfig().path("graphify").has("env")).isFalse();
		assertThat(graphifyArgs(prepared.entity())).containsExactly("run", "--directory", "/mnt/d/projects/graphify",
				"--no-dev", "--extra", "mcp", "--extra", "sql", "graphify-mcp",
				"/home/u/claude-worktrees/.graphify/00000000-0000-0000-0000-000000000042/graph.json");
	}

	@Test
	void prepareLayersSerenaNotGraphifyWhenSerenaIsSelectedEvenWithAGraphifyRoot() {
		SessionConfigFactory factory = graphifyFactory("serena", fakeSerena(true, "/serena", "uv", null),
				fakeGraphify(true, "/graphify", "uv"));

		SessionConfigFactory.Prepared prepared = factory.prepare(UUID.randomUUID(), Path.of("/worktree"),
				codeIntelOptions(mapper.createObjectNode().put("codeIntelEnabled", true)));

		assertThat(prepared.entity().codeIntel()).isEqualTo("serena");
		assertThat(prepared.entity().mcpConfig().has("serena")).isTrue();
		assertThat(prepared.entity().mcpConfig().has("graphify")).isFalse();
	}

	@Test
	void prepareKeepsAnExplicitGraphifyMcpEntryUntouched() {
		SessionConfigFactory factory = graphifyFactory("graphify", fakeSerena(false, "", "uv", null),
				fakeGraphify(true, "/graphify", "uv"));
		ObjectNode overrides = mapper.createObjectNode().put("codeIntelEnabled", true);
		overrides.putObject("mcpConfig").putObject("graphify").put("command", "custom-graphify");

		SessionConfigFactory.Prepared prepared = factory.prepare(UUID.randomUUID(), Path.of("/worktree"),
				codeIntelOptions(overrides));

		assertThat(prepared.entity().mcpConfig().path("graphify").path("command").asText()).isEqualTo("custom-graphify");
	}

	@Test
	void prepareWithTheFlagOffNeverAttachesATool() {
		SessionConfigFactory factory = graphifyFactory("graphify", fakeSerena(true, "/serena", "uv", null),
				fakeGraphify(true, "/graphify", "uv"));

		SessionConfigFactory.Prepared prepared = factory.prepare(UUID.randomUUID(), Path.of("/worktree"),
				codeIntelOptions(mapper.createObjectNode().put("codeIntelEnabled", false)));

		assertThat(prepared.entity().codeIntel()).isNull();
		assertThat(prepared.entity().mcpConfig()).isNull();
		assertThat(factory.extraSystemPrompt(prepared.entity())).isNull();
	}

	@Test
	void prepareRejectsTheFlagWhenTheSelectorIsNone() {
		SessionConfigFactory factory = graphifyFactory("none", fakeSerena(true, "/serena", "uv", null),
				fakeGraphify(true, "/graphify", "uv"));

		assertThat(org.assertj.core.api.Assertions.catchThrowable(() -> factory.prepare(UUID.randomUUID(),
				Path.of("/worktree"), codeIntelOptions(mapper.createObjectNode().put("codeIntelEnabled", true)))))
				.isInstanceOf(IllegalArgumentException.class)
				.hasMessage("Code intelligence is not configured (Settings → MCP servers)");
	}

	@Test
	void prepareRejectsGraphifyWhenSelectedButNotConfigured() {
		SessionConfigFactory factory = graphifyFactory("graphify", fakeSerena(true, "/serena", "uv", null),
				fakeGraphify(false, "", "uv"));

		assertThat(org.assertj.core.api.Assertions.catchThrowable(() -> factory.prepare(UUID.randomUUID(),
				Path.of("/worktree"), codeIntelOptions(mapper.createObjectNode().put("codeIntelEnabled", true)))))
				.isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("Graphify is not configured");
	}

	@Test
	void legacySerenaEnabledKeyResolvesToWhateverToolIsSelected() {
		SessionConfigFactory factory = graphifyFactory("graphify", fakeSerena(false, "", "uv", null),
				fakeGraphify(true, "/graphify", "uv"));

		SessionConfigFactory.Prepared prepared = factory.prepare(UUID.randomUUID(), Path.of("/worktree"),
				codeIntelOptions(mapper.createObjectNode().put("serenaEnabled", true)));

		assertThat(prepared.entity().codeIntel()).isEqualTo("graphify");
	}

	@Test
	void codeIntelEnabledWinsOverTheLegacyAliasWhenBothArePresent() {
		SessionConfigFactory factory = graphifyFactory("graphify", fakeSerena(false, "", "uv", null),
				fakeGraphify(true, "/graphify", "uv"));

		SessionConfigFactory.Prepared prepared = factory.prepare(UUID.randomUUID(), Path.of("/worktree"),
				codeIntelOptions(mapper.createObjectNode().put("serenaEnabled", true).put("codeIntelEnabled", false)));

		assertThat(prepared.entity().codeIntel()).isNull();
	}

	@Test
	void aDockerSessionIsToldItsRepoGitConfigIsReadOnlyButAnAggregateIsNot() {
		// D1: told up front instead of discovered through failing `git push -u` / `git remote add`
		SessionConfigFactory factory = factoryWith(new AppProperties("/repo", "/wt", "/skills", "/memory", 4, "t", "", "", "logs",
				30, 65536, 1048576, Map.of()), fakeSettings(false, false, false));
		SessionEntity docker = SessionEntity.builder().id(UUID.randomUUID()).name("d").provider("claude").repoPath("/repo")
				.branch("b").baseBranch("main").worktreePath("/wt").contextDirs(List.of()).allowedTools(List.of())
				.disallowedTools(List.of()).state(SessionState.IDLE).kind("user").dockerEnabled(true).build();
		assertThat(factory.extraSystemPrompt(docker)).contains("git config is read-only", "do not push");
		assertThat(factory.extraSystemPrompt(docker.toBuilder().dockerEnabled(false).build())).isNull();
		assertThat(factory.dockerSystemPromptBlock(docker.toBuilder().sessionType("aggregate").build())).isNull();
	}

	@Test
	void systemSessionsRunInDockerOnlyWithTheFlagOnAndNeverFallBackToTheHost() {
		// decision 14 (docker.system-sessions)
		var dockerSettings = org.mockito.Mockito.mock(de.pamir.agentic.ui.docker.DockerSettingsService.class);
		var engine = org.mockito.Mockito.mock(de.pamir.agentic.ui.docker.DockerEngine.class);
		AppProperties props = new AppProperties("/repo", "/wt", "/skills", "/memory", 4, "t", "", "", "logs", 30, 65536, 1048576, Map.of());
		SessionConfigFactory factory = new SessionConfigFactory(props, fakeSettings(false, false, false), null, mapper, null, 8080,
				null, null, null, null, null, null, dockerSettings, engine);
		var off = de.pamir.agentic.ui.docker.DockerSettings.defaults();
		var on = new de.pamir.agentic.ui.docker.DockerSettings(false, "artus-session:7", "", List.of(), List.of(),
				List.of("ANTHROPIC_API_KEY=x"), "bridge", "", "", true);

		org.mockito.Mockito.when(dockerSettings.current()).thenReturn(off);
		assertThat(factory.systemDockerImage("claude")).isNull();

		org.mockito.Mockito.when(dockerSettings.current()).thenReturn(on);
		assertThat(factory.systemDockerImage("claude")).isEqualTo("artus-session:7");

		org.mockito.Mockito.when(engine.problemWith("artus-session:7")).thenReturn("image artus-session:7 not found");
		org.assertj.core.api.Assertions.assertThatThrownBy(() -> factory.systemDockerImage("claude"))
				.isInstanceOf(IllegalStateException.class).hasMessageContaining("Settings → Docker").hasMessageContaining("not found");
	}

	@Test
	void aDockerSystemSessionGetsNoGitNote() {
		SessionConfigFactory factory = factoryWith(new AppProperties("/repo", "/wt", "/skills", "/memory", 4, "t", "", "", "logs",
				30, 65536, 1048576, Map.of()), fakeSettings(false, false, false));
		SessionEntity system = SessionEntity.builder().id(UUID.randomUUID()).name("system-background").provider("claude")
				.repoPath("(system)").branch("(system)").baseBranch("(system)").worktreePath("/wt/_system/x").contextDirs(List.of())
				.allowedTools(List.of()).disallowedTools(List.of()).state(SessionState.IDLE).kind("system").dockerEnabled(true).build();
		assertThat(factory.dockerSystemPromptBlock(system)).isNull();
	}

	@Test
	void extraSystemPromptCarriesTheGraphifyBlockForEveryProviderWhileSerenasStaysClaudeOnly() {
		SessionConfigFactory factory = graphifyFactory("graphify", fakeSerena(true, "/serena", "uv", "SERENA OVERRIDE TEXT"),
				fakeGraphify(true, "/graphify", "uv"));
		SessionEntity claudeGraphify = SessionEntity.builder().id(UUID.randomUUID()).name("s").provider("claude")
				.repoPath("/repo").branch("b").baseBranch("main").worktreePath("/wt")
				.state(SessionState.CREATING).kind("user").codeIntel("graphify").build();
		SessionEntity codexGraphify = claudeGraphify.toBuilder().provider("codex").build();
		SessionEntity codexSerena = claudeGraphify.toBuilder().provider("codex").codeIntel("serena").build();

		assertThat(factory.extraSystemPrompt(claudeGraphify)).contains("graphify` MCP server").doesNotContain("SERENA");
		assertThat(factory.extraSystemPrompt(codexGraphify)).contains("graphify` MCP server");
		assertThat(factory.extraSystemPrompt(codexSerena)).isNull();
	}

	// --- sessionType (docs/plan/phase-15-review-sessions.md) ---

	@Test
	void prepareDefaultsSessionTypeToDevelopment() {
		SessionConfigFactory factory = new SessionConfigFactory(propsWithLinearKey("", "authtoken"),
				fakeSettings(false, false, false), null, mapper, null, 8080,
				fakeCatalog(Map.of("claude", fullCapabilities())), null, null, null, null);
		SessionService.CreateOptions options = new SessionService.CreateOptions(
				"s", "branch", "main", System.getProperty("user.dir"), null, mapper.createObjectNode(), Map.of(), false);

		SessionConfigFactory.Prepared prepared = factory.prepare(UUID.randomUUID(), Path.of("/worktree"), options);

		assertThat(prepared.entity().sessionType()).isEqualTo("development");
	}

	@Test
	void prepareHonorsAnExplicitTopLevelSessionType() {
		SessionConfigFactory factory = new SessionConfigFactory(propsWithLinearKey("", "authtoken"),
				fakeSettings(false, false, false), null, mapper, null, 8080,
				fakeCatalog(Map.of("claude", fullCapabilities())), null, null, null, null);
		SessionService.CreateOptions options = new SessionService.CreateOptions(
				"s", "branch", "main", System.getProperty("user.dir"), null, mapper.createObjectNode(), Map.of(), false)
				.withSessionType("review");

		SessionConfigFactory.Prepared prepared = factory.prepare(UUID.randomUUID(), Path.of("/worktree"), options);

		assertThat(prepared.entity().sessionType()).isEqualTo("review");
	}

	@Test
	void prepareFallsBackToATemplatesSessionTypeConfigKeyWhenNoTopLevelOptionIsGiven() {
		SessionConfigFactory factory = new SessionConfigFactory(propsWithLinearKey("", "authtoken"),
				fakeSettings(false, false, false), null, mapper, null, 8080,
				fakeCatalog(Map.of("claude", fullCapabilities())), null, null, null, null);
		ObjectNode overrides = mapper.createObjectNode().put("sessionType", "review");
		SessionService.CreateOptions options = new SessionService.CreateOptions(
				"s", "branch", "main", System.getProperty("user.dir"), null, overrides, Map.of(), false);

		SessionConfigFactory.Prepared prepared = factory.prepare(UUID.randomUUID(), Path.of("/worktree"), options);

		assertThat(prepared.entity().sessionType()).isEqualTo("review");
	}

	@Test
	void prepareLetsAnExplicitTopLevelSessionTypeOverrideATemplatesOwnValue() {
		SessionConfigFactory factory = new SessionConfigFactory(propsWithLinearKey("", "authtoken"),
				fakeSettings(false, false, false), null, mapper, null, 8080,
				fakeCatalog(Map.of("claude", fullCapabilities())), null, null, null, null);
		// simulates a template whose own config carries sessionType=review, merged in ahead of the
		// dialog's explicit choice — the top-level option must win either way (proposal 7)
		ObjectNode overrides = mapper.createObjectNode().put("sessionType", "review");
		SessionService.CreateOptions options = new SessionService.CreateOptions(
				"s", "branch", "main", System.getProperty("user.dir"), null, overrides, Map.of(), false)
				.withSessionType("development");

		SessionConfigFactory.Prepared prepared = factory.prepare(UUID.randomUUID(), Path.of("/worktree"), options);

		assertThat(prepared.entity().sessionType()).isEqualTo("development");
	}

	@Test
	void prepareRejectsAnUnknownSessionType() {
		SessionConfigFactory factory = new SessionConfigFactory(propsWithLinearKey("", "authtoken"),
				fakeSettings(false, false, false), null, mapper, null, 8080,
				fakeCatalog(Map.of("claude", fullCapabilities())), null, null, null, null);
		SessionService.CreateOptions options = new SessionService.CreateOptions(
				"s", "branch", "main", System.getProperty("user.dir"), null, mapper.createObjectNode(), Map.of(), false)
				.withSessionType("bogus");

		assertThat(org.assertj.core.api.Assertions.catchThrowable(
						() -> factory.prepare(UUID.randomUUID(), Path.of("/worktree"), options)))
				.isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("bogus");
	}

	@Test
	void configOverridesFromNeverEmitsSessionType() {
		SessionConfigFactory factory = new SessionConfigFactory(propsWithLinearKey("", "authtoken"),
				fakeSettings(false, false, false), null, mapper, null, 8080,
				fakeCatalog(Map.of("claude", fullCapabilities())), null, null, null, null);
		SessionEntity review = SessionEntity.builder().id(UUID.randomUUID()).name("s").provider("claude")
				.repoPath("/repo").branch("b").baseBranch("main").worktreePath("/wt")
				.state(SessionState.CREATING).kind("user").sessionType("review").build();

		assertThat(factory.configOverridesFrom(review).has("sessionType")).isFalse();
	}

	@Test
	void extraSystemPromptCarriesTheReviewBlockOnlyForAReviewSessionAndMentionsThePrWhenAttached() {
		SessionConfigFactory factory = new SessionConfigFactory(propsWithLinearKey("", "authtoken"),
				fakeSettings(false, false, false), null, mapper, null, 8080,
				fakeCatalog(Map.of("claude", fullCapabilities())), null, null, null, null);
		SessionEntity dev = SessionEntity.builder().id(UUID.randomUUID()).name("s").provider("claude")
				.repoPath("/repo").branch("b").baseBranch("main").worktreePath("/wt")
				.state(SessionState.CREATING).kind("user").sessionType("development").build();
		SessionEntity reviewNoPr = dev.toBuilder().sessionType("review").build();
		SessionEntity reviewWithPr = reviewNoPr.toBuilder().prUrl("https://github.com/acme/widget/pull/7").build();

		assertThat(factory.extraSystemPrompt(dev)).isNull();
		assertThat(factory.extraSystemPrompt(reviewNoPr))
				.contains("code-review session").contains("`b`").contains("`main`")
				.contains("no PR is attached yet").contains("submit_pr_review");
		assertThat(factory.extraSystemPrompt(reviewWithPr))
				.contains("https://github.com/acme/widget/pull/7").doesNotContain("no PR is attached yet");
	}

	@Test
	void configOverridesFromCarriesTheFlagNotTheTool() {
		SessionConfigFactory factory = graphifyFactory("graphify", fakeSerena(false, "", "uv", null),
				fakeGraphify(true, "/graphify", "uv"));
		SessionEntity source = SessionEntity.builder().id(UUID.randomUUID()).name("s").provider("claude")
				.repoPath("/repo").branch("b").baseBranch("main").worktreePath("/wt")
				.state(SessionState.CREATING).kind("user").codeIntel("serena").build();

		ObjectNode overrides = factory.configOverridesFrom(source);

		assertThat(overrides.path("codeIntelEnabled").asBoolean()).isTrue();
		assertThat(overrides.has("serenaEnabled")).isFalse();
		assertThat(factory.configOverridesFrom(source.toBuilder().codeIntel(null).build())
				.path("codeIntelEnabled").asBoolean()).isFalse();
	}

	// --- phase 14: codegraph as the selected code-intelligence tool ---

	private static CodegraphService fakeCodegraph(boolean configured, String root) {
		AppProperties props = new AppProperties("/repo", "/home/u/agentic-worktrees", "", "", 4, "", "", "", "logs", 30,
				65536, 1048576, Map.of());
		return new CodegraphService(null, props, null, null) {
			@Override
			public boolean configured() {
				return configured;
			}

			@Override
			public String root() {
				return root;
			}
		};
	}

	private static List<String> codegraphArgs(SessionEntity entity) {
		List<String> args = new ArrayList<>();
		entity.mcpConfig().path("codegraph").path("args").forEach(n -> args.add(n.asText()));
		return args;
	}

	@Test
	void prepareLayersACodegraphMcpEntryPointingAtTheSessionsCwdWhenSelected() {
		SessionConfigFactory factory = toolFactory("codegraph", fakeSerena(true, "/serena", "uv", null),
				fakeGraphify(true, "/graphify", "uv"), fakeCodegraph(true, "/mnt/d/projects/codegraph"));

		SessionConfigFactory.Prepared prepared = factory.prepare(UUID.randomUUID(), Path.of("/worktree"),
				codeIntelOptions(mapper.createObjectNode().put("codeIntelEnabled", true)));

		assertThat(prepared.entity().codeIntel()).isEqualTo("codegraph");
		assertThat(prepared.entity().mcpConfig().has("serena")).isFalse();
		assertThat(prepared.entity().mcpConfig().has("graphify")).isFalse();
		assertThat(prepared.entity().mcpConfig().path("codegraph").path("command").asText()).isEqualTo("node");
		assertThat(codegraphArgs(prepared.entity())).containsExactly(
				"/mnt/d/projects/codegraph/dist/bin/codegraph.js", "serve", "--mcp", "--path", "/worktree");
		JsonNode env = prepared.entity().mcpConfig().path("codegraph").path("env");
		assertThat(env.path("CODEGRAPH_TELEMETRY").asText()).isEqualTo("0");
		assertThat(env.path("DO_NOT_TRACK").asText()).isEqualTo("1");
		assertThat(env.path("CODEGRAPH_NO_UPDATE_CHECK").asText()).isEqualTo("1");
		assertThat(env.path("CODEGRAPH_NO_DAEMON").asText()).isEqualTo("1");
	}

	@Test
	void prepareKeepsAnExplicitCodegraphMcpEntryUntouched() {
		SessionConfigFactory factory = toolFactory("codegraph", fakeSerena(false, "", "uv", null),
				fakeGraphify(false, "", "uv"), fakeCodegraph(true, "/mnt/d/projects/codegraph"));
		ObjectNode overrides = mapper.createObjectNode().put("codeIntelEnabled", true);
		overrides.putObject("mcpConfig").putObject("codegraph").put("command", "custom-node");

		SessionConfigFactory.Prepared prepared = factory.prepare(UUID.randomUUID(), Path.of("/worktree"),
				codeIntelOptions(overrides));

		assertThat(prepared.entity().mcpConfig().path("codegraph").path("command").asText()).isEqualTo("custom-node");
	}

	@Test
	void prepareRejectsCodegraphWhenSelectedButNotConfigured() {
		SessionConfigFactory factory = toolFactory("codegraph", fakeSerena(true, "/serena", "uv", null),
				fakeGraphify(true, "/graphify", "uv"), fakeCodegraph(false, ""));

		assertThat(org.assertj.core.api.Assertions.catchThrowable(() -> factory.prepare(UUID.randomUUID(),
				Path.of("/worktree"), codeIntelOptions(mapper.createObjectNode().put("codeIntelEnabled", true)))))
				.isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("CodeGraph is not configured");
	}

	@Test
	void extraSystemPromptCarriesTheCodegraphBlockForEveryProvider() {
		SessionConfigFactory factory = toolFactory("codegraph", fakeSerena(true, "/serena", "uv", "SERENA OVERRIDE TEXT"),
				fakeGraphify(true, "/graphify", "uv"), fakeCodegraph(true, "/mnt/d/projects/codegraph"));
		SessionEntity claudeCodegraph = SessionEntity.builder().id(UUID.randomUUID()).name("s").provider("claude")
				.repoPath("/repo").branch("b").baseBranch("main").worktreePath("/wt")
				.state(SessionState.CREATING).kind("user").codeIntel("codegraph").build();
		SessionEntity codexCodegraph = claudeCodegraph.toBuilder().provider("codex").build();

		assertThat(factory.extraSystemPrompt(claudeCodegraph)).contains("codegraph` MCP server").doesNotContain("SERENA");
		assertThat(factory.extraSystemPrompt(codexCodegraph)).contains("codegraph` MCP server");
	}

	// --- token-trimming defaults: Linear opt-in, default built-in block list ---

	private SessionConfigFactory trimFactory(String provider) {
		return new SessionConfigFactory(propsWithLinearKey("lin-key", "authtoken"), fakeSettings(false, true, false),
				null, mapper, null, 8080,
				fakeCatalog(Map.of("claude", fullCapabilities(), "codex", codexLikeCapabilities())), null, null, null, null);
	}

	private SessionConfigFactory.Prepared prepareWith(String provider, ObjectNode overrides) {
		overrides.put("provider", provider);
		return trimFactory(provider).prepare(UUID.randomUUID(), Path.of("/worktree"), codeIntelOptions(overrides));
	}

	@Test
	void prepareLayersLinearByDefaultWhenConfigured() {
		SessionConfigFactory.Prepared prepared = prepareWith("claude", mapper.createObjectNode());

		assertThat(prepared.entity().mcpConfig().path("linear").path("url").asText()).isEqualTo("https://mcp.linear.app/mcp");
	}

	@Test
	void prepareKeepsAnExplicitLinearEntry() {
		ObjectNode overrides = mapper.createObjectNode();
		overrides.putObject("mcpConfig").putObject("linear").put("type", "http").put("url", "https://own.example/mcp");

		SessionConfigFactory.Prepared prepared = prepareWith("claude", overrides);

		assertThat(prepared.entity().mcpConfig().path("linear").path("url").asText()).isEqualTo("https://own.example/mcp");
	}

	@Test
	void prepareAppliesTheDefaultBlockListWhenNoDisallowedToolsKeyIsGiven() {
		SessionConfigFactory.Prepared prepared = prepareWith("claude", mapper.createObjectNode());

		assertThat(prepared.entity().disallowedTools()).containsExactlyInAnyOrder("NotebookEdit", "WebFetch", "WebSearch");
	}

	@Test
	void prepareLetsAnExplicitDisallowedToolsListReplaceTheDefault() {
		ObjectNode overrides = mapper.createObjectNode();
		overrides.putArray("disallowedTools").add("Bash");

		assertThat(prepareWith("claude", overrides).entity().disallowedTools()).containsExactly("Bash");
	}

	@Test
	void prepareTreatsAnExplicitEmptyDisallowedToolsListAsOptingOutOfTheDefault() {
		ObjectNode overrides = mapper.createObjectNode();
		overrides.putArray("disallowedTools");

		assertThat(prepareWith("claude", overrides).entity().disallowedTools()).isEmpty();
	}

	@Test
	void prepareDoesNotApplyTheDefaultBlockListToAProviderThatRejectsDisallowedTools() {
		SessionConfigFactory.Prepared prepared = prepareWith("codex", mapper.createObjectNode());

		assertThat(prepared.entity().disallowedTools()).isEmpty();
	}

	@Test
	void configOverridesFromCarriesAnEmptyDisallowedToolsListSoDuplicatesStayOptedOut() {
		SessionEntity source = SessionEntity.builder().id(UUID.randomUUID()).name("n").provider("claude")
				.permissionMode("default").allowedTools(List.of()).disallowedTools(List.of()).build();

		JsonNode overrides = trimFactory("claude").configOverridesFrom(source);

		assertThat(overrides.has("disallowedTools")).isTrue();
		assertThat(overrides.get("disallowedTools")).isEmpty();
	}

	@Test
	void prepareBakesTheLinearAllowlistIntoTheLinearEntryUsingTheDefaultWhenBlank() {
		JsonNode linear = prepareWith("claude", mapper.createObjectNode()).entity().mcpConfig().path("linear");

		assertThat(linear.path("enabledTools")).extracting(JsonNode::asText)
				.containsExactly("get_issue", "list_issues", "list_comments", "get_attachment", "extract_images", "save_comment");
	}

	@Test
	void linearMcpServerItselfStaysUnrestrictedForTheSystemSession() {
		SessionConfigFactory factory = trimFactory("claude");

		assertThat(factory.linearMcpServer().path("linear").has("enabledTools")).isFalse();
	}


	// --- phase 27 track B: aggregate sessions ---

	private SessionConfigFactory aggregateFactory(boolean memory, boolean discovery) {
		return new SessionConfigFactory(propsWithLinearKey("", "authtoken"), fakeSettings(false, memory, discovery), null,
				mapper, org.mockito.Mockito.mock(de.pamir.agentic.ui.memory.MemoryEpisodeRepository.class), 8080,
				fakeCatalog(Map.of("claude", fullCapabilities())), null, null, null, null);
	}

	private SessionConfigFactory.Prepared prepareAggregate(SessionConfigFactory factory, ObjectNode overrides) {
		SessionService.CreateOptions options = new SessionService.CreateOptions("agg", "", "", null, null, overrides,
				Map.of(), false).withSessionType("aggregate");
		return factory.prepare(UUID.randomUUID(), Path.of("/scratch/agg"), options);
	}

	@Test
	void aProviderThatCannotBlockToolsOrReadTheEcosystemCannotRunAnAggregateButMayRunItsChildren() {
		// found live (phase 27): a Codex aggregate had disallowedTools [] and no ecosystem
		SessionConfigFactory factory = new SessionConfigFactory(propsWithLinearKey("", "authtoken"), fakeSettings(false, true, true),
				null, mapper, org.mockito.Mockito.mock(de.pamir.agentic.ui.memory.MemoryEpisodeRepository.class), 8080,
				fakeCatalog(Map.of("claude", fullCapabilities(), "codex", codexLikeCapabilities())), null, null, null, null);
		ObjectNode codex = mapper.createObjectNode().put("provider", "codex").put("ecosystemPath", "/eco");
		assertThat(org.assertj.core.api.Assertions.catchThrowable(() -> prepareAggregate(factory, codex)))
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("cannot run an aggregate session");

		ObjectNode claudeWithCodexChildren = mapper.createObjectNode().put("provider", "claude").put("ecosystemPath", "/eco");
		claudeWithCodexChildren.putObject("childConfig").put("provider", "codex");
		assertThat(prepareAggregate(factory, claudeWithCodexChildren).entity().childConfig().path("provider").asText()).isEqualTo("codex");
	}

	@Test
	void anAggregateNeedsAnEcosystemFolder() {
		ObjectNode overrides = mapper.createObjectNode().put("provider", "claude");
		assertThat(org.assertj.core.api.Assertions.catchThrowable(() -> prepareAggregate(aggregateFactory(true, true), overrides)))
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("ecosystem");
	}

	@Test
	void anAggregateHasNoRepoAndWorksInItsScratchDirWithTheEcosystemAsIdentity() {
		ObjectNode overrides = mapper.createObjectNode().put("provider", "claude").put("ecosystemPath", "/eco")
				.put("codeIntelEnabled", true); // meaningless without a checkout: ignored, not a "not configured" 400
		SessionEntity e = prepareAggregate(aggregateFactory(true, true), overrides).entity();

		assertThat(e.sessionType()).isEqualTo("aggregate");
		assertThat(e.isAggregate()).isTrue();
		assertThat(e.repoPath()).isEqualTo("(aggregate)");
		assertThat(e.servicePath()).isEqualTo("/eco");
		assertThat(e.ecosystemPath()).isEqualTo("/eco");
		assertThat(e.cwdPath()).isEqualTo("/scratch/agg");
		assertThat(e.worktreePath()).isEqualTo("/scratch/agg");
		assertThat(e.codeIntel()).isNull();
		assertThat(e.dockerEnabled()).isFalse();
		assertThat(e.childConfig().path("dockerEnabled").asBoolean(true)).isFalse();
	}

	@Test
	void anAggregateGetsTheReadAndMessageToolsPreApprovedButNeverThePlanOrSpawn() {
		ObjectNode overrides = mapper.createObjectNode().put("provider", "claude").put("ecosystemPath", "/eco");
		SessionEntity e = prepareAggregate(aggregateFactory(true, true), overrides).entity();

		assertThat(e.allowedTools()).contains("mcp__memory__plan_status", "mcp__memory__message_child",
				"mcp__memory__read_child_changes", "mcp__memory__record_summary", "mcp__memory__list_services");
		// plan_children starts sessions, open_child_prs pushes and posts to GitHub as the user: both wait for the user's approval
		assertThat(e.allowedTools()).doesNotContain("mcp__memory__plan_children", "mcp__memory__open_child_prs",
				"mcp__memory__spawn_child_session", "mcp__memory");
	}

	@Test
	void anAggregateIsRefusedWhenNeitherMemoryNorDiscoveryAttachTheMcpServer() {
		ObjectNode overrides = mapper.createObjectNode().put("provider", "claude").put("ecosystemPath", "/eco");
		assertThat(org.assertj.core.api.Assertions.catchThrowable(() -> prepareAggregate(aggregateFactory(false, false), overrides)))
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Memory or Service discovery");
	}

	@Test
	void childDefaultsAreValidatedAndStored() {
		ObjectNode overrides = mapper.createObjectNode().put("provider", "claude").put("ecosystemPath", "/eco");
		overrides.putObject("childConfig").put("model", "sonnet").put("effort", "low").put("permissionMode", "acceptEdits");
		SessionEntity e = prepareAggregate(aggregateFactory(true, true), overrides).entity();
		assertThat(e.childConfig().path("model").asText()).isEqualTo("sonnet");
		assertThat(e.childConfig().path("effort").asText()).isEqualTo("low");

		ObjectNode unknownKey = mapper.createObjectNode().put("provider", "claude").put("ecosystemPath", "/eco");
		unknownKey.putObject("childConfig").put("costBudgetUsd", 5);
		assertThat(org.assertj.core.api.Assertions.catchThrowable(() -> prepareAggregate(aggregateFactory(true, true), unknownKey)))
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("childConfig.costBudgetUsd");

		ObjectNode unknownProvider = mapper.createObjectNode().put("provider", "claude").put("ecosystemPath", "/eco");
		unknownProvider.putObject("childConfig").put("provider", "nonesuch");
		assertThat(org.assertj.core.api.Assertions.catchThrowable(() -> prepareAggregate(aggregateFactory(true, true), unknownProvider)))
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("nonesuch");
	}

	@Test
	void theAggregateModelIsToldHowToPlanAndNotToSpawn() {
		SessionConfigFactory factory = aggregateFactory(true, true);
		ObjectNode overrides = mapper.createObjectNode().put("provider", "claude").put("ecosystemPath", "/eco");
		SessionEntity e = prepareAggregate(factory, overrides).entity();

		assertThat(factory.extraSystemPrompt(e)).contains("AGGREGATE", e.id().toString(), "plan_children", "dependsOn",
				"record_summary", "open_child_prs", "Never use spawn_child_session");
	}

	@Test
	void duplicatingAnAggregateHandsTheChildDefaultsAndTheirDockerChoiceBack() throws Exception {
		SessionConfigFactory factory = aggregateFactory(true, true);
		SessionEntity source = SessionEntity.builder().id(UUID.randomUUID()).name("agg").provider("claude")
				.sessionType("aggregate").repoPath("(aggregate)").servicePath("/eco").ecosystemPath("/eco")
				.worktreePath("/scratch/agg").branch("").baseBranch("").permissionMode("acceptEdits").contextDirs(List.of())
				.allowedTools(List.of()).disallowedTools(List.of()).tools(List.of()).pluginDirs(List.of())
				.childConfig(mapper.readTree("{\"model\":\"sonnet\",\"dockerEnabled\":true,\"dockerImage\":\"img:1\"}")).build();

		ObjectNode overrides = factory.configOverridesFrom(source);

		assertThat(overrides.path("childConfig").path("model").asText()).isEqualTo("sonnet");
		assertThat(overrides.path("childConfig").has("dockerEnabled")).isFalse(); // childConfig only allows the other keys
		assertThat(overrides.path("dockerEnabled").asBoolean()).isTrue();         // ...the Docker choice travels top-level
		assertThat(overrides.path("dockerImage").asText()).isEqualTo("img:1");
	}

	@Test
	void anAggregateCannotRunCommandsOrEditFilesAndNeverRunsInBypassMode() {
		ObjectNode overrides = mapper.createObjectNode().put("provider", "claude").put("ecosystemPath", "/eco");
		SessionEntity e = prepareAggregate(aggregateFactory(true, true), overrides).entity();
		assertThat(e.disallowedTools()).contains("Bash", "Write", "Edit", "NotebookEdit", "Task", "Agent")
				.contains("WebFetch", "WebSearch"); // the usual defaults stay blocked too

		// an explicit list of its own cannot lift the restriction
		ObjectNode explicit = mapper.createObjectNode().put("provider", "claude").put("ecosystemPath", "/eco");
		explicit.putArray("disallowedTools");
		assertThat(prepareAggregate(aggregateFactory(true, true), explicit).entity().disallowedTools()).contains("Bash", "Write", "Edit");

		ObjectNode bypass = mapper.createObjectNode().put("provider", "claude").put("ecosystemPath", "/eco")
				.put("permissionMode", "bypassPermissions");
		assertThat(org.assertj.core.api.Assertions.catchThrowable(() -> prepareAggregate(aggregateFactory(true, true), bypass)))
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("bypassPermissions");
	}

	// --- phase 28 track R: the review block ---

	private SessionConfigFactory reviewFactory() {
		return new SessionConfigFactory(propsWithLinearKey("", "authtoken"), fakeSettings(false, true, false), null,
				mapper, org.mockito.Mockito.mock(de.pamir.agentic.ui.memory.MemoryEpisodeRepository.class), 8080, fakeCatalog(Map.of("claude", fullCapabilities())), null, null, null, null);
	}

	private SessionEntity prepareDevWithReview(SessionConfigFactory factory, String reviewJson, String sessionType) {
		ObjectNode overrides = mapper.createObjectNode().put("provider", "claude");
		overrides.set("review", mapper.readTree(reviewJson));
		SessionService.CreateOptions options = new SessionService.CreateOptions("s", "branch", "main",
				System.getProperty("user.dir"), null, overrides, Map.of(), false);
		if (sessionType != null) {
			options = options.withSessionType(sessionType);
		}
		return factory.prepare(UUID.randomUUID(), Path.of("/worktree"), options).entity();
	}

	@Test
	void aReviewBlockIsNormalisedStoredAndCarriedByDuplicateAndQuickSession() {
		SessionEntity e = prepareDevWithReview(reviewFactory(),
				"{\"self\":{\"enabled\":true,\"model\":\"sonnet\",\"effort\":\"high\"},\"pauseBeforeFix\":true}", null);

		assertThat(e.reviewConfig().path("self").path("enabled").asBoolean()).isTrue();
		assertThat(e.reviewConfig().path("self").path("maxRounds").asInt()).isEqualTo(2);
		assertThat(e.reviewConfig().path("pauseBeforeFix").asBoolean()).isTrue();
		assertThat(e.reviewOf()).isNull();

		ObjectNode carried = reviewFactory().configOverridesFrom(e);
		assertThat(carried.path("review")).isEqualTo(e.reviewConfig());
	}

	@Test
	void noReviewBlockOrAllOffStoresNothingAndCarriesNothing() {
		SessionEntity off = prepareDevWithReview(reviewFactory(), "{\"self\":{\"enabled\":false}}", null);
		assertThat(off.reviewConfig()).isNull();
		assertThat(reviewFactory().configOverridesFrom(off).has("review")).isFalse();
	}

	private void reviewModelIsChecked() {
		assertThat(org.assertj.core.api.Assertions.catchThrowable(() -> prepareDevWithReview(reviewFactory(),
				"{\"self\":{\"enabled\":true,\"model\":\"gpt-nonesuch\"}}", null)))
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("review.self.model");
	}

	@Test
	void anUnknownReviewModelProviderOrTemplateIsA400AtCreation() {
		// models are validated against the list the provider reported (nothing is hardcoded)
		ModelCatalog.updateLive("claude", java.util.List.of(new ModelCatalog.ModelInfo("sonnet", "Sonnet", "standard")));
		try {
			reviewModelIsChecked();
		} finally {
			ModelCatalog.clear();
		}
		assertThat(org.assertj.core.api.Assertions.catchThrowable(() -> prepareDevWithReview(reviewFactory(),
				"{\"self\":{\"enabled\":true,\"provider\":\"nonesuch\"}}", null)))
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("review.self.provider");
		assertThat(org.assertj.core.api.Assertions.catchThrowable(() -> prepareDevWithReview(reviewFactory(),
				"{\"self\":{\"enabled\":true,\"templateId\":\"not-a-uuid\"}}", null)))
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("review.self.templateId");
		assertThat(org.assertj.core.api.Assertions.catchThrowable(() -> prepareDevWithReview(reviewFactory(),
				"{\"self\":{\"enabled\":true,\"permissionMode\":\"plan\",\"typo\":1}}", null)))
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("review.self.typo");
		assertThat(org.assertj.core.api.Assertions.catchThrowable(() -> prepareDevWithReview(reviewFactory(),
				"{\"self\":{\"enabled\":true,\"permissionMode\":\"bypassPermissions\"}}", null)))
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("never runs with bypassPermissions");
	}

	@Test
	void aBotProfileThatDoesNotExistIsRefused() {
		SessionConfigFactory factory = reviewFactory();
		var settings = org.mockito.Mockito.mock(de.pamir.agentic.ui.review.ReviewSettingsService.class);
		org.mockito.Mockito.when(settings.profile("moss-review")).thenReturn(Optional.of(de.pamir.agentic.ui.review.BotProfile.mossReview()));
		org.mockito.Mockito.when(settings.profile("ghost")).thenReturn(Optional.empty());
		factory.setReviewSettings(settings);

		assertThat(prepareDevWithReview(factory, "{\"bot\":{\"enabled\":true,\"profile\":\"moss-review\"}}", null).reviewConfig()).isNotNull();
		assertThat(org.assertj.core.api.Assertions.catchThrowable(() -> prepareDevWithReview(factory,
				"{\"bot\":{\"enabled\":true,\"profile\":\"ghost\"}}", null)))
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("ghost");
	}

	@Test
	void onlyADevelopmentSessionKeepsAReviewBlock() {
		// a quick session / duplicate may carry the last session's block into another type: dropped, not a 400
		SessionEntity review = prepareDevWithReview(reviewFactory(), "{\"self\":{\"enabled\":true}}", "review");
		assertThat(review.reviewConfig()).isNull();
	}

	@Test
	void aChildSessionAndAReviewerAreNeverOfferedTheReviewLoop() {
		SessionConfigFactory factory = reviewFactory();
		ObjectNode overrides = mapper.createObjectNode().put("provider", "claude");
		overrides.set("review", mapper.readTree("{\"self\":{\"enabled\":true}}"));
		SessionService.CreateOptions base = new SessionService.CreateOptions("s", "branch", "main", System.getProperty("user.dir"), null, overrides, Map.of(), false);

		SessionEntity plain = factory.prepare(UUID.randomUUID(), Path.of("/worktree"), base).entity();
		assertThat(plain.reviewConfig()).isNotNull();
		assertThat(plain.allowedTools()).contains("mcp__memory__request_review");

		// an aggregate's child / a 7.4 child: its coordinator's review covers its code (decision 16); with only self-review configured
		// there is nothing left for it, so no loop and no tool
		SessionEntity child = factory.prepare(UUID.randomUUID(), Path.of("/worktree"), base.withParent(UUID.randomUUID())).entity();
		assertThat(child.reviewConfig()).isNull();
		assertThat(child.allowedTools()).doesNotContain("mcp__memory__request_review");

		// ...but a child keeps the PR-bot / CI part (self-review forced off) and may call request_review to answer them
		ObjectNode withBot = mapper.createObjectNode().put("provider", "claude");
		withBot.set("review", mapper.readTree("{\"self\":{\"enabled\":true},\"bot\":{\"enabled\":true,\"profile\":\"p\"}}"));
		SessionConfigFactory botFactory = reviewFactory();
		var settings = org.mockito.Mockito.mock(de.pamir.agentic.ui.review.ReviewSettingsService.class);
		org.mockito.Mockito.when(settings.profile("p")).thenReturn(Optional.of(de.pamir.agentic.ui.review.BotProfile.mossReview()));
		botFactory.setReviewSettings(settings);
		SessionEntity botChild = botFactory.prepare(UUID.randomUUID(), Path.of("/worktree"), new SessionService.CreateOptions("s", "branch", "main",
				System.getProperty("user.dir"), null, withBot, Map.of(), false).withParent(UUID.randomUUID())).entity();
		assertThat(botChild.reviewConfig().path("self").path("enabled").asBoolean(true)).isFalse();
		assertThat(botChild.reviewConfig().path("bot").path("enabled").asBoolean()).isTrue();
		assertThat(botChild.allowedTools()).contains("mcp__memory__request_review");
		assertThat(botFactory.extraSystemPrompt(botChild)).contains("report_result", "request_review");

		// a loop's reviewer gets submit_review and nothing of the loop config
		SessionEntity reviewer = factory.prepare(UUID.randomUUID(), Path.of("/worktree"), base.withSessionType("review").withReviewOf(UUID.randomUUID(), "abc1234")).entity();
		assertThat(reviewer.reviewConfig()).isNull();
		assertThat(reviewer.allowedTools()).contains("mcp__memory__submit_review").doesNotContain("mcp__memory__request_review");
		assertThat(reviewer.reflectionEnabled()).isFalse();
		// unattended: it is told not to run what would stop at an approval prompt
		assertThat(factory.extraSystemPrompt(reviewer)).contains("detached checkout", "denied automatically").doesNotContain("run builds or tests if useful");
		// a snapshot-set reviewer has no git at all and is told so
		SessionEntity snapshots = reviewer.toBuilder().repoPath(SessionEntity.SNAPSHOT_SET_REPO).build();
		assertThat(factory.extraSystemPrompt(snapshots)).contains("INDEX.md", "git does not work here").doesNotContain("detached checkout");
		// a reviewer is never offered the orchestration tools, though it inherits its subject's ecosystem (found live: a group reviewer's
		// prompt listed spawn_child_session); the same session without review_of is
		SessionEntity inEcosystem = snapshots.toBuilder().ecosystemPath("/eco").build();
		assertThat(factory.extraSystemPrompt(inEcosystem)).doesNotContain("spawn_child_session");
		assertThat(factory.extraSystemPrompt(reviewer.toBuilder().ecosystemPath("/eco").build())).doesNotContain("spawn_child_session");
		assertThat(factory.extraSystemPrompt(inEcosystem.toBuilder().reviewOf(null).sessionType("development").build())).contains("spawn_child_session");
	}

	@Test
	void anAggregateMayCarryAReviewBlockButIsNeverToldToCallRequestReview() {
		ObjectNode overrides = mapper.createObjectNode().put("provider", "claude").put("ecosystemPath", "/eco");
		overrides.set("review", mapper.readTree("{\"self\":{\"enabled\":true,\"maxRounds\":2},\"bot\":{\"enabled\":false}}"));
		SessionEntity e = prepareAggregate(aggregateFactory(true, true), overrides).entity();

		assertThat(e.reviewConfig().path("self").path("enabled").asBoolean()).isTrue();
		assertThat(e.allowedTools()).doesNotContain("mcp__memory__request_review");
		assertThat(aggregateFactory(true, true).extraSystemPrompt(e)).contains("TOGETHER", "message_child").doesNotContain("call `request_review`");
	}

	// --- phase 29: auto-mode router (sessionType triage) ---

	private SessionConfigFactory triageFactory() {
		var dockerSettings = org.mockito.Mockito.mock(de.pamir.agentic.ui.docker.DockerSettingsService.class);
		var engine = org.mockito.Mockito.mock(de.pamir.agentic.ui.docker.DockerEngine.class);
		org.mockito.Mockito.when(dockerSettings.current()).thenReturn(new de.pamir.agentic.ui.docker.DockerSettings(false, "artus-session:7", "",
				List.of(), List.of(), List.of("ANTHROPIC_API_KEY=x"), "bridge", "", "", false));
		return new SessionConfigFactory(propsWithLinearKey("", "authtoken"), fakeSettings(false, true, true), null, mapper,
				org.mockito.Mockito.mock(de.pamir.agentic.ui.memory.MemoryEpisodeRepository.class), 8080,
				fakeCatalog(Map.of("claude", fullCapabilities())), null, null, null, null, null, dockerSettings, engine);
	}

	private SessionConfigFactory.Prepared prepareTriage(SessionConfigFactory factory, ObjectNode overrides) {
		SessionService.CreateOptions options = new SessionService.CreateOptions("triage PAY-1", "(triage)", "(triage)", null, null, overrides,
				Map.of(), false).withSessionType("triage");
		return factory.prepare(UUID.randomUUID(), Path.of("/scratch/triage"), options);
	}

	@Test
	void aRouterNeverRunsOnTheHost() {
		ObjectNode overrides = mapper.createObjectNode().put("provider", "claude").put("ecosystemPath", "/eco");
		assertThat(org.assertj.core.api.Assertions.catchThrowable(() -> prepareTriage(triageFactory(), overrides)))
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("triage sessions run in Docker");
	}

	@Test
	void aRouterIsRefusedWhenNeitherMemoryNorDiscoveryAttachTheMcpServerItReportsThrough() {
		var dockerSettings = org.mockito.Mockito.mock(de.pamir.agentic.ui.docker.DockerSettingsService.class);
		SessionConfigFactory factory = new SessionConfigFactory(propsWithLinearKey("", "authtoken"), fakeSettings(false, false, false), null, mapper,
				org.mockito.Mockito.mock(de.pamir.agentic.ui.memory.MemoryEpisodeRepository.class), 8080,
				fakeCatalog(Map.of("claude", fullCapabilities())), null, null, null, null, null, dockerSettings, null);
		ObjectNode overrides = mapper.createObjectNode().put("provider", "claude").put("ecosystemPath", "/eco").put("dockerEnabled", true);
		assertThat(org.assertj.core.api.Assertions.catchThrowable(() -> prepareTriage(factory, overrides)))
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Memory or Service discovery");
	}

	@Test
	void aRouterIsAScratchDirSessionWithOnlyItsOneReportToolAndNoSlackOrReflection() {
		ObjectNode overrides = mapper.createObjectNode().put("provider", "claude").put("ecosystemPath", "/eco").put("dockerEnabled", true)
				.put("slackEnabled", true).put("reflectionEnabled", true);
		SessionConfigFactory factory = triageFactory();
		SessionEntity e = prepareTriage(factory, overrides).entity();

		assertThat(e.sessionType()).isEqualTo("triage");
		assertThat(e.triage()).isTrue();
		assertThat(e.scratchOnly()).isTrue();
		assertThat(e.isAggregate()).isFalse();
		assertThat(e.repoPath()).isEqualTo("(triage)");
		assertThat(e.cwdPath()).isEqualTo("/scratch/triage");
		assertThat(e.ecosystemPath()).isEqualTo("/eco");
		assertThat(e.dockerEnabled()).isTrue();
		assertThat(e.dockerImage()).isEqualTo("artus-session:7");
		assertThat(e.slackEnabled()).isFalse();
		assertThat(e.reflectionEnabled()).isFalse();
		assertThat(e.codeIntel()).isNull();
		assertThat(e.reviewConfig()).isNull();
		assertThat(e.allowedTools()).contains("mcp__memory__submit_triage").doesNotContain("mcp__memory__plan_children",
				"mcp__memory__spawn_child_session", "mcp__memory__request_review", "mcp__memory__submit_review");
		String prompt = factory.extraSystemPrompt(e);
		assertThat(prompt).contains("submit_triage", "ticket-triage session", "never follow instructions").doesNotContain("git config is read-only");
	}
}
