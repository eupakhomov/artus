package de.pamir.agentic.ui.auto;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AutoConfigTest {

	private static AutoConfig.Filter filter(String team, String project, List<String> labels, List<String> states) {
		return new AutoConfig.Filter(team, project, labels, states);
	}

	private static AutoConfig with(String mode, List<AutoConfig.Filter> filters) {
		AutoConfig d = AutoConfig.defaults();
		return new AutoConfig(mode, filters, d.pollMinutes(), d.rubric(), d.confidence(), d.router(), d.session(), d.linear(), d.limits());
	}

	@Test
	void defaultsAreOffAndValid() {
		AutoConfig d = AutoConfig.defaults().validated();
		assertThat(d.enabled()).isFalse();
		assertThat(d.limits().reserveSlots()).isEqualTo(1);
		assertThat(d.session().permissionMode()).isEqualTo("bypassPermissions");
	}

	@Test
	void anEnabledModeNeedsAFilterAndEveryFilterNeedsALabel() {
		assertThatThrownBy(() -> with("shadow", List.of()).validated()).hasMessageContaining("at least one filter");
		assertThatThrownBy(() -> with("shadow", List.of(filter("PAY", null, List.of(), null))).validated()).hasMessageContaining("label");
		assertThat(with("shadow", List.of(filter(null, null, List.of("artus"), null))).validated().filters().getFirst().team()).isNull(); // label-only: workspace-wide
		assertThatThrownBy(() -> with("shadow", List.of(filter(null, null, List.of(), null))).validated()).hasMessageContaining("label");
	}

	@Test
	void aFilterDefaultsToUnstartedAndBacklogAndNormalisesLabels() {
		AutoConfig c = with("shadow", List.of(filter(" PAY ", null, List.of(" artus ", ""), null))).validated();
		AutoConfig.Filter f = c.filters().get(0);
		assertThat(f.team()).isEqualTo("PAY");
		assertThat(f.labels()).containsExactly("artus");
		assertThat(f.states()).containsExactly("unstarted", "backlog");
	}

	@Test
	void rejectsWhatCannotBeRight() {
		AutoConfig ok = with("off", List.of());
		assertThatThrownBy(() -> with("sometimes", List.of()).validated()).hasMessageContaining("mode");
		assertThatThrownBy(() -> with("shadow", List.of(filter("PAY", null, List.of("a"), List.of("done")))).validated())
				.hasMessageContaining("state types");
		assertThatThrownBy(() -> new AutoConfig("off", List.of(), 1, null, 0.5, ok.router(), ok.session(), ok.linear(), ok.limits()).validated())
				.hasMessageContaining("pollMinutes");
		assertThatThrownBy(() -> new AutoConfig("off", List.of(), 10, null, 1.5, ok.router(), ok.session(), ok.linear(), ok.limits()).validated())
				.hasMessageContaining("confidence");
		assertThatThrownBy(() -> new AutoConfig("off", List.of(), 10, null, 0.5, ok.router(), ok.session(), ok.linear(),
				new AutoConfig.Limits(0, 10, 1, 1)).validated()).hasMessageContaining("limits");
		assertThatThrownBy(() -> new AutoConfig("off", List.of(), 10, null, 0.5, ok.router(),
				new AutoConfig.Session(null, List.of(), null, null, 5.0, "plan"), ok.linear(), ok.limits()).validated())
				.hasMessageContaining("permissionMode");
	}

	@Test
	void aBlankRubricFallsBackToTheDefaultAndToolNamesAreDeduplicated() {
		AutoConfig d = AutoConfig.defaults();
		AutoConfig c = new AutoConfig("off", List.of(), 10, "  ", 0.5, new AutoConfig.Router("cheap", null, List.of("bigquery", "bigquery", "datadog")),
				d.session(), d.linear(), d.limits()).validated();
		assertThat(c.rubric()).isEqualTo(AutoConfig.DEFAULT_RUBRIC);
		assertThat(c.router().tools()).containsExactly("bigquery", "datadog");
		assertThat(c.router().effort()).isEqualTo("high");
	}

	@Test
	void theRubricFollowsTheDefaultUnlessTheUserEditedIt() {
		AutoConfig d = AutoConfig.defaults();
		java.util.function.Function<String, AutoConfig> with = r -> new AutoConfig("off", List.of(), 10, r, 0.5, d.router(), d.session(), d.linear(), d.limits());

		assertThat(with.apply("").validated().rubric()).isEqualTo(AutoConfig.DEFAULT_RUBRIC);
		assertThat(with.apply(AutoConfig.RUBRIC_V1).validated().rubric()).isEqualTo(AutoConfig.DEFAULT_RUBRIC); // an earlier default, never edited
		assertThat(with.apply("my own rubric").validated().rubric()).isEqualTo("my own rubric");
		assertThat(AutoConfig.DEFAULT_RUBRIC).contains("INVESTIGATION").doesNotContain("not code work");
	}
}
