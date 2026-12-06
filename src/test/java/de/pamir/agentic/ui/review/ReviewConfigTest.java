package de.pamir.agentic.ui.review;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ReviewConfigTest {

	private final ObjectMapper mapper = new ObjectMapper();

	private ObjectNode normalize(String json) {
		return ReviewConfig.normalize(mapper.readTree(json), mapper);
	}

	@Test
	void absentNullAndAllOffAreNoLoop() {
		assertThat(ReviewConfig.normalize(null, mapper)).isNull();
		assertThat(ReviewConfig.normalize(mapper.nullNode(), mapper)).isNull();
		assertThat(normalize("{}")).isNull();
		assertThat(normalize("{\"self\":{\"enabled\":false},\"bot\":{\"enabled\":false},\"ci\":{\"fix\":false}}")).isNull();
	}

	@Test
	void fillsDefaultsAndKeepsOnlyKnownShape() {
		ObjectNode r = normalize("{\"self\":{\"enabled\":true,\"provider\":\"codex\",\"effort\":\"high\"}}");
		assertThat(r.path("self").path("enabled").asBoolean()).isTrue();
		assertThat(r.path("self").path("maxRounds").asInt()).isEqualTo(2);
		assertThat(r.path("self").path("provider").asText()).isEqualTo("codex");
		assertThat(r.path("openPr").asText()).isEqualTo("auto");
		assertThat(r.path("bot").path("enabled").asBoolean()).isFalse();
		assertThat(r.path("ci").path("maxRounds").asInt()).isEqualTo(3);
		assertThat(r.path("pauseBeforeFix").asBoolean()).isFalse();
		assertThat(ReviewConfig.selfEnabled(r)).isTrue();
		assertThat(ReviewConfig.botEnabled(r)).isFalse();
		assertThat(ReviewConfig.ciFix(r)).isFalse();
	}

	@Test
	void botAloneAndCiAloneAreLoops() {
		assertThat(ReviewConfig.botEnabled(normalize("{\"bot\":{\"enabled\":true,\"profile\":\"moss-review\"}}"))).isTrue();
		assertThat(ReviewConfig.ciFix(normalize("{\"ci\":{\"fix\":true}}"))).isTrue();
	}

	@Test
	void rejectsUnknownKeysBadTypesAndRanges() {
		assertThatThrownBy(() -> normalize("{\"selff\":{}}")).hasMessageContaining("review.selff");
		assertThatThrownBy(() -> normalize("{\"self\":{\"enabled\":true,\"model2\":\"x\"}}")).hasMessageContaining("review.self.model2");
		assertThatThrownBy(() -> normalize("{\"self\":{\"enabled\":\"yes\"}}")).hasMessageContaining("true or false");
		assertThatThrownBy(() -> normalize("{\"self\":{\"enabled\":true,\"maxRounds\":0}}")).hasMessageContaining("maxRounds");
		assertThatThrownBy(() -> normalize("{\"self\":{\"enabled\":true,\"maxRounds\":99}}")).hasMessageContaining("maxRounds");
		assertThatThrownBy(() -> normalize("{\"self\":{\"enabled\":true,\"effort\":\"turbo\"}}")).hasMessageContaining("effort");
		assertThatThrownBy(() -> normalize("{\"self\":{\"enabled\":true,\"permissionMode\":\"yolo\"}}")).hasMessageContaining("permissionMode");
		assertThatThrownBy(() -> normalize("{\"self\":{\"enabled\":true},\"openPr\":\"sometimes\"}")).hasMessageContaining("openPr");
		assertThatThrownBy(() -> normalize("{\"bot\":{\"enabled\":true}}")).hasMessageContaining("profile");
		assertThatThrownBy(() -> normalize("[]")).hasMessageContaining("JSON object");
	}

	@Test
	void botProfileValidation() {
		BotProfile ok = BotProfile.mossReview().validated();
		assertThat(ok.logins()).containsExactly("moss-code-review-agent[bot]");

		assertThatThrownBy(() -> new BotProfile("", List.of("x"), "on_open", "none", null, "review", null, 10, 5, null).validated())
				.hasMessageContaining("name");
		assertThatThrownBy(() -> new BotProfile("p", List.of(), "on_open", "none", null, "review", null, 10, 5, null).validated())
				.hasMessageContaining("login");
		assertThatThrownBy(() -> new BotProfile("p", List.of("b"), "on_open", "comment", null, "review", null, 10, 5, null).validated())
				.hasMessageContaining("triggerComment");
		assertThatThrownBy(() -> new BotProfile("p", List.of("b"), "on_open", "none", null, "check_run", null, 10, 5, null).validated())
				.hasMessageContaining("checkRunName");
		assertThatThrownBy(() -> new BotProfile("p", List.of("b"), "weekly", "none", null, "review", null, 10, 5, null).validated())
				.hasMessageContaining("firstRound");
		assertThatThrownBy(() -> new BotProfile("p", List.of("b"), "on_open", "comment", "/a\n/b", "review", null, 10, 5, null).validated())
				.hasMessageContaining("one line");
		assertThatThrownBy(() -> new BotProfile("p", List.of("b"), "on_open", "none", null, "review", null, 10, 5, "([").validated())
				.hasMessageContaining("regex");
		assertThatThrownBy(() -> new BotProfile("p", List.of("b"), "on_open", "none", null, "review", null, 10, 0, null).validated())
				.hasMessageContaining("timeoutMinutes");
	}

	@Test
	void settingsPatchRoundTripAndProfileReference() {
		var store = new java.util.HashMap<String, String>();
		var settings = new ReviewSettingsService(new FakeSettings(store), mapper);
		assertThat(settings.botProfiles()).extracting(BotProfile::name).containsExactly("moss-review");
		assertThat(settings.defaults().isEmpty()).isTrue();

		JsonNode patch = mapper.readTree("{\"defaults\":{\"self\":{\"enabled\":true},\"bot\":{\"enabled\":true,\"profile\":\"moss-review\"}}}");
		var view = settings.patch(patch);
		assertThat(view.defaults().path("bot").path("profile").asText()).isEqualTo("moss-review");
		assertThat(settings.defaults().path("self").path("enabled").asBoolean()).isTrue();

		assertThatThrownBy(() -> settings.patch(mapper.readTree("{\"defaults\":{\"bot\":{\"enabled\":true,\"profile\":\"nope\"}}}")))
				.hasMessageContaining("does not exist");
		assertThatThrownBy(() -> settings.patch(mapper.readTree(
				"{\"botProfiles\":[{\"name\":\"a\",\"logins\":[\"x\"],\"rerun\":\"none\"},{\"name\":\"a\",\"logins\":[\"y\"],\"rerun\":\"none\"}]}")))
				.hasMessageContaining("duplicate");
		// failed patches changed nothing
		assertThat(settings.botProfiles()).extracting(BotProfile::name).containsExactly("moss-review");

		settings.patch(mapper.readTree("{\"botProfiles\":[{\"name\":\"rabbit\",\"logins\":[\"coderabbitai[bot]\"],"
				+ "\"firstRound\":\"on_open\",\"rerun\":\"on_push\",\"quietSeconds\":60,\"timeoutMinutes\":20}],\"defaults\":{}}"));
		assertThat(settings.profile("rabbit")).isPresent();
		assertThat(settings.profile("moss-review")).isEmpty();
	}

	/** Minimal in-memory stand-in for the settings table. */
	private static final class FakeSettings extends de.pamir.agentic.ui.config.SettingsRepository {
		private final java.util.Map<String, String> store;

		FakeSettings(java.util.Map<String, String> store) {
			super(null);
			this.store = store;
		}

		@Override
		public java.util.Optional<String> get(String key) {
			return java.util.Optional.ofNullable(store.get(key));
		}

		@Override
		public void set(String key, String value) {
			store.put(key, value);
		}
	}

	@Test
	void aChildCarriesTheCoordinatorsBotAndCiPartWithSelfReviewOff() {
		var cfg = mapper.readTree("{\"self\":{\"enabled\":true},\"openPr\":\"auto\",\"bot\":{\"enabled\":true},\"ci\":{\"fix\":true}}");
		var child = ReviewConfig.childLoopBlock(cfg, false);
		assertThat(ReviewConfig.selfEnabled(child)).isFalse();
		assertThat(ReviewConfig.botEnabled(child)).isTrue();
		assertThat(ReviewConfig.ciFix(child)).isTrue();
		assertThat(ReviewConfig.selfEnabled(cfg)).isTrue(); // the coordinator's own block is untouched
		assertThat(ReviewConfig.ciFix(ReviewConfig.childLoopBlock(cfg, true))).isFalse(); // a publisher's CI stays with its chain
		assertThat(ReviewConfig.childLoopBlock(mapper.readTree("{\"self\":{\"enabled\":true},\"bot\":{\"enabled\":false},\"ci\":{\"fix\":false}}"), false)).isNull();
		assertThat(ReviewConfig.childLoopBlock(null, false)).isNull();
	}

	@Test
	void reportOnlyChecksDefaultToTheVulnerabilityGatesAndCanBeOverriddenOrSwitchedOff() {
		var mapper = new ObjectMapper();
		assertThat(ReviewConfig.reportOnlyChecks(mapper.createObjectNode())).isEqualTo(ReviewConfig.DEFAULT_REPORT_ONLY_CHECKS);
		assertThat(ReviewConfig.isReportOnly("cve-scan", ReviewConfig.DEFAULT_REPORT_ONLY_CHECKS)).isTrue();
		assertThat(ReviewConfig.isReportOnly("Wiz Scan", ReviewConfig.DEFAULT_REPORT_ONLY_CHECKS)).isTrue();
		assertThat(ReviewConfig.isReportOnly("build / gradle-build", ReviewConfig.DEFAULT_REPORT_ONLY_CHECKS)).isFalse();

		var cfg = mapper.readTree("{\"ci\":{\"fix\":true,\"reportOnly\":[\"license-check\"]}}");
		assertThat(ReviewConfig.reportOnlyChecks(cfg)).containsExactly("license-check");
		assertThat(ReviewConfig.reportOnlyChecks(mapper.readTree("{\"ci\":{\"fix\":true,\"reportOnly\":[]}}"))).isEmpty();
		assertThat(ReviewConfig.isReportOnly("cve-scan", List.of())).isFalse();
	}

	@Test
	void reportOnlyIsValidatedAndKeptInTheNormalizedBlock() {
		var mapper = new ObjectMapper();
		var out = normalize("{\"ci\":{\"fix\":true,\"reportOnly\":[\" license \"]}}");

		assertThat(out.path("ci").path("reportOnly").get(0).asText()).isEqualTo("license");
		assertThatThrownBy(() -> normalize("{\"ci\":{\"fix\":true,\"reportOnly\":\"cve\"}}")).hasMessageContaining("reportOnly");
	}
}
