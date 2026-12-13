package dev.dashaun.advisorloop.advisor;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class BuildConfigArtifactsTest {

	private static final String ABC_SHA256 = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";

	@Test
	void restores_only_when_checkout_commit_and_advisors_recorded_inputs_still_match(@TempDir Path repo)
			throws Exception {
		Path pom = Files.writeString(repo.resolve("pom.xml"), "abc");
		Path directory = Files.createDirectories(repo.resolve("target/.advisor"));
		Path config = Files.writeString(directory.resolve("build-config.json"), "{}");
		Path hashes = Files.writeString(directory.resolve("inputs-hashes.json"), """
				{"pom.xml":"%s"}
				""".formatted(ABC_SHA256));
		var artifacts = BuildConfigArtifacts.capture(repo, "commit-1").orElseThrow();
		Files.delete(config);
		Files.delete(hashes);

		assertThat(artifacts.restore(repo, "commit-2")).isFalse();
		assertThat(config).doesNotExist();

		assertThat(artifacts.restore(repo, "commit-1")).isTrue();
		assertThat(config).exists();
		assertThat(hashes).exists();

		// Never overwrite an already-present build configuration.
		assertThat(artifacts.restore(repo, "commit-1")).isFalse();

		Files.delete(config);
		Files.delete(hashes);
		Files.writeString(pom, "changed");
		assertThat(artifacts.restore(repo, "commit-1")).isFalse();
		assertThat(config).doesNotExist();
		assertThat(hashes).doesNotExist();
	}

	@Test
	void capture_requires_a_commit_and_restore_rejects_paths_outside_the_repository(@TempDir Path root)
			throws Exception {
		Path outside = Files.writeString(root.resolve("outside.xml"), "abc");
		Path repo = Files.createDirectories(root.resolve("repo"));
		Path directory = Files.createDirectories(repo.resolve("target/.advisor"));
		Files.writeString(directory.resolve("build-config.json"), "{}");
		Files.writeString(directory.resolve("inputs-hashes.json"), """
				{"../%s":"%s"}
				""".formatted(outside.getFileName(), ABC_SHA256));

		assertThat(BuildConfigArtifacts.capture(repo, "")).isEmpty();
		var artifacts = BuildConfigArtifacts.capture(repo, "commit-1").orElseThrow();
		Files.delete(directory.resolve("build-config.json"));
		Files.delete(directory.resolve("inputs-hashes.json"));

		assertThat(artifacts.restore(repo, "commit-1")).isFalse();
		assertThat(directory.resolve("build-config.json")).doesNotExist();
	}

	@Test
	void fingerprint_detects_creation_and_rewrites(@TempDir Path repo) throws Exception {
		assertThat(BuildConfigArtifacts.fingerprint(repo)).isEmpty();

		Path directory = Files.createDirectories(repo.resolve("target/.advisor"));
		Path config = Files.writeString(directory.resolve("build-config.json"), "{\"v\":1}");
		String first = BuildConfigArtifacts.fingerprint(repo).orElseThrow();

		Files.writeString(config, "{\"v\":2}");
		String second = BuildConfigArtifacts.fingerprint(repo).orElseThrow();
		assertThat(second).isNotEqualTo(first);
	}

}
