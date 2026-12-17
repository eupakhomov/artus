package de.pamir.agentic.ui.docker;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DockerSettingsTest {

	private static DockerSettings with(List<String> mounts, List<String> pass, List<String> overrides, String net, String cpus, String mem) {
		return new DockerSettings(true, " ", "", mounts, pass, overrides, net, cpus, mem, false);
	}

	@Test
	void defaultsAreValidAndPassTheGatewayVariables() {
		DockerSettings d = DockerSettings.defaults().validated();
		assertThat(d.image()).isEqualTo("artus-session:latest");
		assertThat(d.envPassthrough()).contains("ANTHROPIC_BASE_URL", "ANTHROPIC_AUTH_TOKEN");
		assertThat(d.defaultEnabled()).isFalse();
	}

	@Test
	void blanksNormalizeAndListsDedupe() {
		DockerSettings d = with(List.of(" /a/.m2 ", "/a/.m2", ""), List.of("A", "A"), List.of(), " ", null, null).validated();
		assertThat(d.image()).isEqualTo("artus-session:latest");
		assertThat(d.network()).isEqualTo("bridge");
		assertThat(d.extraMounts()).containsExactly("/a/.m2");
		assertThat(d.envPassthrough()).containsExactly("A");
	}

	@Test
	void mountParsing() {
		assertThat(DockerSettings.parseMount("/h/x")).isEqualTo(new DockerSettings.Mount("/h/x", "/h/x", false));
		assertThat(DockerSettings.parseMount("/h/x:/c:ro")).isEqualTo(new DockerSettings.Mount("/h/x", "/c", true));
		assertThat(DockerSettings.parseMount("/h/x:rw").readOnly()).isFalse();
		assertThatThrownBy(() -> DockerSettings.parseMount("rel/x")).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> DockerSettings.parseMount("/a:/b:/c")).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> DockerSettings.parseMount("/a,b")).isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void rejectsBadValues() {
		assertThatThrownBy(() -> with(List.of(), List.of("1BAD"), List.of(), "bridge", "", "").validated()).hasMessageContaining("1BAD");
		assertThatThrownBy(() -> with(List.of(), List.of(), List.of("NOVALUE"), "bridge", "", "").validated()).hasMessageContaining("NAME=value");
		assertThatThrownBy(() -> with(List.of(), List.of(), List.of(), "bad net", "", "").validated()).hasMessageContaining("network");
		assertThatThrownBy(() -> with(List.of(), List.of(), List.of(), "bridge", "two", "").validated()).hasMessageContaining("cpus");
		assertThatThrownBy(() -> with(List.of(), List.of(), List.of(), "bridge", "", "lots").validated()).hasMessageContaining("memory");
	}

	@Test
	void patchMergesOntoTheCurrentSettingsAndRejectsBadInput() {
		var repo = org.mockito.Mockito.mock(de.pamir.agentic.ui.config.SettingsRepository.class);
		var mapper = new tools.jackson.databind.ObjectMapper();
		var service = new DockerSettingsService(repo, mapper);
		org.mockito.Mockito.when(repo.get("docker.config")).thenReturn(java.util.Optional.empty());

		DockerSettings merged = service.patch(mapper.readTree("{\"defaultEnabled\":true,\"extraMounts\":[\"/a/.m2\"]}"));
		assertThat(merged.defaultEnabled()).isTrue();
		assertThat(merged.extraMounts()).containsExactly("/a/.m2");
		assertThat(merged.envPassthrough()).contains("ANTHROPIC_BASE_URL"); // untouched fields keep their value
		org.mockito.Mockito.verify(repo).set(org.mockito.ArgumentMatchers.eq("docker.config"), org.mockito.ArgumentMatchers.contains("/a/.m2"));

		assertThatThrownBy(() -> service.patch(mapper.readTree("{\"extraMounts\":[\"rel/path\"]}")))
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("absolute");
		assertThatThrownBy(() -> service.patch(mapper.readTree("[1]"))).isInstanceOf(IllegalArgumentException.class);
	}

	@Test
	void aLoopbackBoundBackendIsNotReachableFromAContainer() {
		var repo = org.mockito.Mockito.mock(de.pamir.agentic.ui.config.SettingsRepository.class);
		var mapper = new tools.jackson.databind.ObjectMapper();
		for (String loopback : new String[] {"127.0.0.1", "localhost", "::1", "[::1]"}) {
			assertThat(new DockerSettingsService(repo, mapper, loopback).backendProblem()).as(loopback).contains("0.0.0.0");
		}
		assertThat(new DockerSettingsService(repo, mapper, "0.0.0.0").backendProblem()).isNull();
		assertThat(new DockerSettingsService(repo, mapper, "").backendProblem()).isNull();
		assertThat(new DockerSettingsService(repo, mapper, "192.168.1.5").backendProblem()).isNull();
	}

	@Test
	void anImageThatWouldBeParsedAsADockerFlagIsRefused() {
		// it sits right before the command in `docker run`: "--privileged" would make the next word the image
		for (String bad : List.of("--privileged", "-v", "img name", "a,b", "")) {
			org.assertj.core.api.Assertions.assertThatThrownBy(() -> DockerSettings.requireImage(bad))
					.isInstanceOf(IllegalArgumentException.class);
		}
		for (String ok : List.of("artus-session:latest", "ghcr.io/acme/artus-jdk:21", "img@sha256:abc123", "localhost:5000/x/y:1.2")) {
			org.assertj.core.api.Assertions.assertThat(DockerSettings.requireImage(ok)).isEqualTo(ok);
		}
	}

	@Test
	void anAliasPassesOneHostVariableUnderAnotherNameAndNeverPutsTheValueInTheSettings() {
		DockerSettings d = with(List.of(), List.of("GITHUB_TOKEN_PRIVATE_REPO=ORG_GRADLE_PROJECT_githubTokenPrivateRepo", "PLAIN"), List.of("X=1"), "bridge", null, null).validated();

		java.util.Map<String, String> env = DockerEnv.resolve(d, name -> switch (name) {
			case "ORG_GRADLE_PROJECT_githubTokenPrivateRepo" -> "tok";
			case "PLAIN" -> "p";
			default -> null;
		}, null);

		assertThat(env).containsEntry("GITHUB_TOKEN_PRIVATE_REPO", "tok").containsEntry("PLAIN", "p").doesNotContainKey("ORG_GRADLE_PROJECT_githubTokenPrivateRepo");
		assertThat(d.envPassthrough()).doesNotContain("tok");
		// a host variable that is not set simply passes nothing
		assertThat(DockerEnv.resolve(d, name -> null, null)).doesNotContainKey("GITHUB_TOKEN_PRIVATE_REPO");
	}

	@Test
	void aMalformedAliasIsRefused() {
		assertThatThrownBy(() -> with(List.of(), List.of("A=b c"), List.of(), "bridge", null, null).validated()).hasMessageContaining("INNER=HOST");
		assertThatThrownBy(() -> with(List.of(), List.of("=X"), List.of(), "bridge", null, null).validated()).hasMessageContaining("INNER=HOST");
	}
}
