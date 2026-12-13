package dev.dashaun.advisorloop.mapping;

import dev.dashaun.advisorloop.config.AdvisorProperties;
import dev.dashaun.advisorloop.support.TestProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MappingSnapshotsTest {

	@Test
	void readers_do_not_see_unvalidated_changes_and_stale_writers_cannot_publish(@TempDir Path workspace)
			throws Exception {
		var props = TestProperties.at(workspace);
		var snapshots = new MappingSnapshots(props);
		try (var first = snapshots.open(); var competing = snapshots.open()) {
			Files.writeString(first.directory().resolve("first.json"), "{}");
			try (var reader = snapshots.open()) {
				assertThat(reader.directory()).isEmptyDirectory();
			}
			assertThat(snapshots.publish(first)).isTrue();

			Files.writeString(competing.directory().resolve("second.json"), "{}");
			assertThat(snapshots.publish(competing)).isFalse();
			assertThat(props.mappingsDir().resolve("first.json")).exists();
			assertThat(props.mappingsDir().resolve("second.json")).doesNotExist();
		}
		assertThat(props.mappingWorkDir()).isEmptyDirectory();
	}

	@Test
	void publishing_updates_existing_files_and_advances_the_revision(@TempDir Path workspace) throws Exception {
		var props = TestProperties.at(workspace);
		Files.createDirectories(props.mappingsDir());
		Files.writeString(props.mappingsDir().resolve("spring-boot.json"), "{\"coordinates\":[\"a:one\"]}");
		var snapshots = new MappingSnapshots(props);

		String before;
		try (var snapshot = snapshots.open()) {
			before = snapshot.revision();
			Files.writeString(snapshot.directory().resolve("spring-boot.json"),
					"{\"coordinates\":[\"a:one\",\"a:two\"]}");
			assertThat(snapshots.publish(snapshot)).isTrue();
		}

		try (var after = snapshots.open()) {
			assertThat(after.revision()).isNotEqualTo(before);
			assertThat(Files.readString(after.directory().resolve("spring-boot.json"))).contains("a:one", "a:two");
		}
	}

	@Test
	void merge_strategy_changes_the_snapshot_revision(@TempDir Path workspace) throws Exception {
		var overrideProps = TestProperties.at(workspace);
		var replaceProps = new AdvisorProperties(overrideProps.orgs(), overrideProps.staleness(),
				overrideProps.workspace(), overrideProps.botPrefix(), overrideProps.advisorBinary(),
				overrideProps.gitBinary(), overrideProps.ghBinary(), overrideProps.githubHost(), overrideProps.gitlab(),
				overrideProps.defaultBranchFallback(), overrideProps.unmappedMarker(), overrideProps.skipArchived(),
				overrideProps.skipForks(), overrideProps.dryRun(),
				new AdvisorProperties.Mappings("mappings", ".mapping-work", "replace"), overrideProps.branches(),
				overrideProps.process(), overrideProps.git(), overrideProps.errorRules());

		try (var first = new MappingSnapshots(overrideProps).open();
				var second = new MappingSnapshots(replaceProps).open()) {
			assertThat(first.revision()).isNotEqualTo(second.revision());
		}
	}

	@Test
	void a_closed_snapshot_cannot_publish(@TempDir Path workspace) throws Exception {
		var props = TestProperties.at(workspace);
		var snapshots = new MappingSnapshots(props);
		MappingSnapshots.Snapshot closed = snapshots.open();
		Files.writeString(closed.directory().resolve("first.json"), "{}");
		closed.close();

		assertThat(snapshots.publish(closed)).isFalse();
		assertThat(props.mappingsDir().resolve("first.json")).doesNotExist();
	}

	@Test
	void a_failed_publish_restores_previously_written_files(@TempDir Path workspace) throws Exception {
		var props = TestProperties.at(workspace);
		Files.createDirectories(props.mappingsDir());
		Path existing = Files.writeString(props.mappingsDir().resolve("a-existing.json"), "{\"v\":1}");
		// A directory at the second target forces Files.move to fail after the first file
		// is replaced.
		Files.createDirectories(props.mappingsDir().resolve("z-blocking.json"));
		var snapshots = new MappingSnapshots(props);

		try (var snapshot = snapshots.open()) {
			Files.writeString(snapshot.directory().resolve("a-existing.json"), "{\"v\":2}");
			Files.writeString(snapshot.directory().resolve("b-new.json"), "{\"v\":1}");
			Files.writeString(snapshot.directory().resolve("z-blocking.json"), "{\"v\":1}");

			assertThatThrownBy(() -> snapshots.publish(snapshot)).isInstanceOf(UncheckedIOException.class);
		}

		assertThat(Files.readString(existing)).isEqualTo("{\"v\":1}");
		assertThat(props.mappingsDir().resolve("b-new.json")).doesNotExist();
	}

}
