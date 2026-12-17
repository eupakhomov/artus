package de.pamir.agentic.ui.integration;

import de.pamir.agentic.ui.integration.TicketLaunchRepository.Launch;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** {@link TicketLaunchRepository} against a live Postgres (V31): the origin and the definition of done an auto launch carries. */
@Tag("integration")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Transactional
class TicketLaunchRepositoryDbTest {

	@Autowired
	private TicketLaunchRepository repo;

	private final ObjectMapper mapper = new JsonMapper();

	@Test
	void aBoardLaunchKeepsItsOldShapeAndAnAutoLaunchCarriesOriginAndDod() {
		Launch board = repo.insert("TST-1", "t", "TST", List.of("/eco/a"), null, "b", "p", null, mapper.createObjectNode(), null);
		assertThat(board.origin()).isEqualTo("board");
		assertThat(board.auto()).isFalse();
		assertThat(board.dod()).isNull();

		Launch auto = repo.insert("TST-2", "t", "TST", List.of(), null, "b2", "p", null, mapper.createObjectNode(), null, "auto",
				mapper.readTree("[{\"item\":\"x\",\"check\":\"y\"}]"));
		Launch read = repo.get(auto.id());
		assertThat(read.auto()).isTrue();
		assertThat(read.dod().get(0).path("item").asText()).isEqualTo("x");
	}

	@Test
	void theWorkingAheadQueueCountsOnlyUnstartedAutoLaunches() {
		int before = repo.countQueuedAuto();
		repo.insert("TST-3", "t", "TST", List.of(), null, "b", "p", null, mapper.createObjectNode(), null, "board", null);
		Launch auto = repo.insert("TST-4", "t", "TST", List.of(), null, "b", "p", null, mapper.createObjectNode(), null, "auto", null);
		assertThat(repo.countQueuedAuto()).isEqualTo(before + 1);

		repo.transition(auto.id(), "queued", "starting", null, null);
		repo.started(auto.id(), UUID.randomUUID());
		assertThat(repo.countQueuedAuto()).isEqualTo(before);
		assertThat(repo.autoSessionIds()).hasSize(repo.autoSessionIds().size()).isNotEmpty();
	}
}
