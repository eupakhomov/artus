package de.pamir.agentic.ui.tools;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * Self-healing for plugin directories. Both CLIs install a plugin under a <em>versioned</em> cache folder
 * ({@code …/cache/<marketplace>/<plugin>/<version>}) and delete the old one on update, so a path stored in the
 * tool catalog or baked into a session goes stale without anyone touching Artus. {@link #current} maps such a
 * path to where the plugin lives now; a path that still exists is returned untouched.
 */
public final class PluginPaths {

	private static final Logger log = LoggerFactory.getLogger(PluginPaths.class);

	private PluginPaths() {
	}

	/**
	 * Returns {@code stored} when it is a directory. Otherwise, for a {@code cache/<marketplace>/<plugin>/<version>}
	 * path: Claude's {@code installed_plugins.json} entry for {@code <plugin>@<marketplace>} (the authority on the
	 * installed version), else the most recently modified sibling version folder (Codex has no such file). Anything
	 * else — or nothing found — returns {@code stored} unchanged, so the caller reports the original path.
	 */
	public static String current(String stored, Path home) {
		if (stored == null || stored.isBlank()) {
			return stored;
		}
		Path path = Path.of(stored);
		if (Files.isDirectory(path)) {
			return stored;
		}
		Path plugin = path.getParent();
		Path marketplace = plugin == null ? null : plugin.getParent();
		Path cache = marketplace == null ? null : marketplace.getParent();
		if (cache == null || cache.getFileName() == null || !"cache".equals(cache.getFileName().toString())) {
			return stored;
		}
		Optional<Path> healed = fromInstalledPlugins(home, plugin.getFileName() + "@" + marketplace.getFileName())
				.or(() -> newestSibling(plugin));
		healed.ifPresent(p -> log.info("plugin directory {} is gone, using {}", stored, p));
		return healed.map(Path::toString).orElse(stored);
	}

	private static Optional<Path> fromInstalledPlugins(Path home, String key) {
		Path file = home.resolve(".claude/plugins/installed_plugins.json");
		if (!Files.isRegularFile(file)) {
			return Optional.empty();
		}
		try {
			JsonNode installs = new JsonMapper().readTree(Files.readString(file)).path("plugins").path(key);
			for (JsonNode install : installs) {
				Path dir = Path.of(install.path("installPath").asText(""));
				if (Files.isDirectory(dir)) {
					return Optional.of(dir);
				}
			}
		} catch (IOException | RuntimeException e) {
			log.warn("cannot read {}: {}", file, e.getMessage());
		}
		return Optional.empty();
	}

	private static Optional<Path> newestSibling(Path pluginDir) {
		if (!Files.isDirectory(pluginDir)) {
			return Optional.empty();
		}
		try (Stream<Path> versions = Files.list(pluginDir)) {
			return versions.filter(Files::isDirectory).max(Comparator.comparingLong(p -> p.toFile().lastModified()));
		} catch (IOException e) {
			return Optional.empty();
		}
	}
}
