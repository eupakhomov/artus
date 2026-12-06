package de.pamir.agentic.ui.tools;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class PluginPathsTest {

	private static Path dir(Path p) throws Exception {
		return Files.createDirectories(p);
	}

	@Test
	void anExistingDirectoryIsKept(@TempDir Path home) throws Exception {
		Path d = dir(home.resolve(".claude/plugins/cache/m/dd/1.0"));

		assertThat(PluginPaths.current(d.toString(), home)).isEqualTo(d.toString());
	}

	@Test
	void aClaudePluginFollowsInstalledPluginsJson(@TempDir Path home) throws Exception {
		Path old = home.resolve(".claude/plugins/cache/mkt/dd/0.7.17");
		Path now = dir(home.resolve(".claude/plugins/cache/mkt/dd/0.7.19"));
		dir(home.resolve(".claude/plugins/cache/mkt/dd/0.7.20-unregistered")); // newer on disk, but not the installed one
		Files.writeString(home.resolve(".claude/plugins/installed_plugins.json"),
				"{\"plugins\":{\"dd@mkt\":[{\"installPath\":\"" + now + "\"}]}}");

		assertThat(PluginPaths.current(old.toString(), home)).isEqualTo(now.toString());
	}

	@Test
	void withoutThatFileTheNewestSiblingVersionIsUsed(@TempDir Path home) throws Exception {
		Path old = home.resolve(".codex/plugins/cache/mkt/airtable/1.0.0");
		Path v1 = dir(home.resolve(".codex/plugins/cache/mkt/airtable/1.1.0"));
		Path v2 = dir(home.resolve(".codex/plugins/cache/mkt/airtable/1.2.0"));
		v1.toFile().setLastModified(1_000);
		v2.toFile().setLastModified(2_000);

		assertThat(PluginPaths.current(old.toString(), home)).isEqualTo(v2.toString());
	}

	@Test
	void aPathOutsideTheVersionedCacheIsNeverSubstituted(@TempDir Path home) throws Exception {
		dir(home.resolve(".codex/.tmp/plugins/plugins/other"));
		String gone = home.resolve(".codex/.tmp/plugins/plugins/datadog").toString();

		assertThat(PluginPaths.current(gone, home)).isEqualTo(gone);
	}

	@Test
	void nothingInstalledReturnsTheStoredPathSoTheErrorNamesIt(@TempDir Path home) {
		String gone = home.resolve(".claude/plugins/cache/mkt/dd/0.7.17").toString();

		assertThat(PluginPaths.current(gone, home)).isEqualTo(gone);
	}

	@Test
	void resolveUsesTheHealedDirectory(@TempDir Path home) throws Exception {
		Path now = dir(home.resolve(".claude/plugins/cache/mkt/dd/2.0"));
		String gone = home.resolve(".claude/plugins/cache/mkt/dd/1.0").toString();
		String catalog = "[{\"name\":\"dd\",\"kind\":\"plugin\",\"source\":\"claude\",\"path\":\"" + gone + "\"}]";
		var mapper = new tools.jackson.databind.json.JsonMapper();

		var res = ToolCatalog.resolve(java.util.List.of("dd"), ToolCatalog.parse(catalog, mapper), true, true, v -> null, mapper,
				p -> PluginPaths.current(p, home));

		assertThat(res.pluginDirs()).containsExactly(now.toString());
	}
}
