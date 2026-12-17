package de.pamir.agentic.ui.docker;

import java.util.List;
import java.util.regex.Pattern;

/**
 * Persisted Docker configuration (Settings → "Docker"; docs/plan/phase-27-docker-and-aggregate-sessions.md
 * Track A). Non-secret only: {@code envPassthrough} holds variable <em>names</em> whose values come from the
 * backend's own environment, {@code envOverrides} ({@code NAME=value}) replaces a value for the container only
 * (e.g. {@code ANTHROPIC_BASE_URL=http://host.docker.internal:4000}) and must not carry secrets.
 */
public record DockerSettings(
		/** New sessions run in Docker unless the create dialog / template says otherwise. */
		boolean defaultEnabled,
		/** Default image for sessions that do not name their own. */
		String image,
		/** Parent of the per-session CLI homes (mounted rw, removed on close); blank = {@code ~/agentic-docker-home}. */
		String homeRoot,
		/** Extra bind mounts, {@code host[:container][:ro|rw]}; container path defaults to the host path, mode to rw. */
		List<String> extraMounts,
		/** Names of backend environment variables passed into the container ({@code -e NAME}, value never on the command line). */
		List<String> envPassthrough,
		/** {@code NAME=value} pairs replacing/adding a container-only value. */
		List<String> envOverrides,
		/** {@code docker run --network}; open ({@code bridge}) in v1. */
		String network,
		/** {@code --cpus}, blank = unlimited. */
		String cpus,
		/** {@code --memory} ({@code 512m}, {@code 4g}), blank = unlimited. */
		String memory,
		/** Run the three system-session lanes in the same image too (scratch dir only). */
		boolean systemSessions
) {

	public static final String DEFAULT_IMAGE = "artus-session:latest";
	static final List<String> DEFAULT_PASSTHROUGH = List.of("ANTHROPIC_BASE_URL", "ANTHROPIC_AUTH_TOKEN", "ANTHROPIC_API_KEY");

	private static final Pattern ENV_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
	/**
	 * An image reference ({@code name[:tag][@digest]}, optionally with a registry). It lands in {@code docker run}'s argv right
	 * before the command, so a value starting with {@code -} would be parsed as a flag — {@code --privileged} would turn the
	 * next word into the image and run the session privileged. Never accepted.
	 */
	private static final Pattern IMAGE = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._/:@-]{0,254}");

	/** Throws {@link IllegalArgumentException} (→ 400) unless {@code image} is a plain image reference. */
	public static String requireImage(String image) {
		if (image == null || !IMAGE.matcher(image).matches()) {
			throw new IllegalArgumentException("docker image '" + image + "' is not a valid image reference (name[:tag][@digest])");
		}
		return image;
	}
	private static final Pattern NETWORK = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.-]*");
	private static final Pattern CPUS = Pattern.compile("\\d+(\\.\\d+)?");
	private static final Pattern MEMORY = Pattern.compile("\\d+[bkmgBKMG]?");

	public static DockerSettings defaults() {
		return new DockerSettings(false, DEFAULT_IMAGE, "", List.of(), DEFAULT_PASSTHROUGH, List.of(), "bridge", "", "", false);
	}

	/** A mount line parsed and checked; {@code container} defaults to {@code host}. */
	public record Mount(String host, String container, boolean readOnly) {
	}

	/** Normalizes blanks/nulls and throws {@link IllegalArgumentException} (→ 400) on anything invalid. */
	public DockerSettings validated() {
		String img = requireImage(image == null || image.isBlank() ? DEFAULT_IMAGE : image.strip());
		String net = network == null || network.isBlank() ? "bridge" : network.strip();
		if (!NETWORK.matcher(net).matches()) {
			throw new IllegalArgumentException("docker network '" + net + "' is not a valid network name");
		}
		String cpu = cpus == null ? "" : cpus.strip();
		if (!cpu.isEmpty() && !CPUS.matcher(cpu).matches()) {
			throw new IllegalArgumentException("docker cpus must be a number like 2 or 1.5, got '" + cpu + "'");
		}
		String mem = memory == null ? "" : memory.strip();
		if (!mem.isEmpty() && !MEMORY.matcher(mem).matches()) {
			throw new IllegalArgumentException("docker memory must look like 512m or 4g, got '" + mem + "'");
		}
		String home = homeRoot == null ? "" : homeRoot.strip();
		if (!home.isEmpty()) {
			requireAbsolute(home, "home root");
		}
		List<String> mounts = clean(extraMounts);
		mounts.forEach(DockerSettings::parseMount);
		List<String> pass = clean(envPassthrough);
		for (String entry : pass) {
			int eq = entry.indexOf('=');
			String name = eq < 0 ? entry : entry.substring(0, eq);
			String source = eq < 0 ? entry : entry.substring(eq + 1);
			if (!ENV_NAME.matcher(name).matches() || !ENV_NAME.matcher(source).matches()) {
				throw new IllegalArgumentException("env passthrough '" + entry + "' must be a variable name, or INNER=HOST to pass the host's HOST variable as INNER");
			}
		}
		List<String> overrides = clean(envOverrides);
		for (String pair : overrides) {
			int eq = pair.indexOf('=');
			if (eq <= 0 || !ENV_NAME.matcher(pair.substring(0, eq)).matches()) {
				throw new IllegalArgumentException("env override '" + pair + "' must look like NAME=value");
			}
		}
		return new DockerSettings(defaultEnabled, img, home, mounts, pass, overrides, net, cpu, mem, systemSessions);
	}

	/** Parses one {@code host[:container][:ro|rw]} line; absolute paths only, no commas (they break {@code --mount}). */
	public static Mount parseMount(String line) {
		String[] parts = line.split(":", -1);
		boolean ro = false;
		int n = parts.length;
		if (n > 1 && (parts[n - 1].equals("ro") || parts[n - 1].equals("rw"))) {
			ro = parts[n - 1].equals("ro");
			n--;
		}
		if (n < 1 || n > 2) {
			throw new IllegalArgumentException("mount '" + line + "' must look like /host[:/container][:ro|rw]");
		}
		String host = parts[0];
		String container = n == 2 ? parts[1] : host;
		requireAbsolute(host, "mount host path");
		requireAbsolute(container, "mount container path");
		return new Mount(host, container, ro);
	}

	private static void requireAbsolute(String path, String what) {
		if (!path.startsWith("/")) {
			throw new IllegalArgumentException(what + " '" + path + "' must be an absolute path");
		}
		requireNoWhitespaceOrComma(path, what);
	}

	private static void requireNoWhitespaceOrComma(String value, String what) {
		if (value.contains(",") || value.chars().anyMatch(Character::isWhitespace)) {
			throw new IllegalArgumentException(what + " '" + value + "' must not contain commas or whitespace");
		}
	}

	private static List<String> clean(List<String> in) {
		return in == null ? List.of() : in.stream().filter(s -> s != null && !s.isBlank()).map(String::strip).distinct().toList();
	}
}
