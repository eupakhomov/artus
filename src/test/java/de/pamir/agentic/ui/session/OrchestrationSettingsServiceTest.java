package de.pamir.agentic.ui.session;

import de.pamir.agentic.ui.config.SettingsRepository;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OrchestrationSettingsServiceTest {

	private final SettingsRepository repo = mock(SettingsRepository.class);
	private final OrchestrationSettingsService service = new OrchestrationSettingsService(repo);

	@Test
	void defaultsToFiveWhenNothingIsStored() {
		when(repo.get("orchestration.max-children")).thenReturn(Optional.empty());
		assertThat(service.maxChildren()).isEqualTo(5);
	}

	@Test
	void readsTheStoredValueAndToleratesGarbageAndOutOfRangeEdits() {
		when(repo.get("orchestration.max-children")).thenReturn(Optional.of(" 8 "));
		assertThat(service.maxChildren()).isEqualTo(8);
		when(repo.get("orchestration.max-children")).thenReturn(Optional.of("lots"));
		assertThat(service.maxChildren()).isEqualTo(5);                    // a hand-edited value never breaks orchestration
		when(repo.get("orchestration.max-children")).thenReturn(Optional.of("99"));
		assertThat(service.maxChildren()).isEqualTo(12);
		when(repo.get("orchestration.max-children")).thenReturn(Optional.of("0"));
		assertThat(service.maxChildren()).isEqualTo(1);
	}

	@Test
	void savingValidatesTheRangeInsteadOfSilentlyClamping() {
		assertThat(service.setMaxChildren(7)).isEqualTo(7);
		verify(repo).set("orchestration.max-children", "7");
		assertThatThrownBy(() -> service.setMaxChildren(0)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("between 1 and 12");
		assertThatThrownBy(() -> service.setMaxChildren(13)).isInstanceOf(IllegalArgumentException.class);
	}
}
