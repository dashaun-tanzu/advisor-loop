package dev.dashaun.advisorloop.advisor;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;

public record BuildConfigArtifacts(Path directory, String commit, byte[] config, byte[] hashes) {

	private static final Logger log = LoggerFactory.getLogger(BuildConfigArtifacts.class);

	private static final JsonMapper mapper = new JsonMapper();

	private static final String CONFIG = "build-config.json";

	private static final String HASHES = "inputs-hashes.json";

	public static Optional<BuildConfigArtifacts> capture(Path repository, String commit) {
		if (commit == null || commit.isBlank()) {
			return Optional.empty();
		}
		for (String build : new String[] { "target", "build" }) {
			Path relative = Path.of(build, ".advisor");
			Path directory = repository.resolve(relative);
			try {
				if (Files.isRegularFile(directory.resolve(CONFIG)) && Files.isRegularFile(directory.resolve(HASHES))) {
					return Optional
						.of(new BuildConfigArtifacts(relative, commit, Files.readAllBytes(directory.resolve(CONFIG)),
								Files.readAllBytes(directory.resolve(HASHES))));
				}
			}
			catch (IOException e) {
				log.debug("Could not capture the Advisor build configuration", e);
			}
		}
		return Optional.empty();
	}

	/**
	 * Returns a content fingerprint for the current {@code build-config.json}, if
	 * present, so callers can detect when an Advisor command generates or rewrites it.
	 */
	public static Optional<String> fingerprint(Path repository) {
		for (String build : new String[] { "target", "build" }) {
			Path config = repository.resolve(build).resolve(".advisor").resolve(CONFIG);
			try {
				if (Files.isRegularFile(config)) {
					return Optional.of(build + ":" + digest(Files.readAllBytes(config)));
				}
			}
			catch (IOException e) {
				log.debug("Could not fingerprint Advisor build configuration at {}", config, e);
			}
		}
		return Optional.empty();
	}

	public boolean restore(Path repository, String currentCommit) {
		if (currentCommit == null || !commit.equals(currentCommit)) {
			return false;
		}
		Path destination = repository.resolve(directory);
		try {
			if (Files.exists(destination.resolve(CONFIG)) || Files.exists(destination.resolve(HASHES))
					|| !matchesInputs(repository)) {
				return false;
			}
			Files.createDirectories(destination);
			// Write the configuration last so Advisor only sees it with its matching
			// hashes.
			try {
				Files.write(destination.resolve(HASHES), hashes);
				Files.write(destination.resolve(CONFIG), config);
				return true;
			}
			catch (IOException e) {
				Files.deleteIfExists(destination.resolve(CONFIG));
				Files.deleteIfExists(destination.resolve(HASHES));
				throw e;
			}
		}
		catch (IOException | RuntimeException e) {
			log.debug("Advisor will regenerate the build configuration", e);
			return false;
		}
	}

	private boolean matchesInputs(Path repository) throws IOException {
		JsonNode inputs = mapper.readTree(hashes);
		if (inputs == null || !inputs.isObject() || inputs.isEmpty()) {
			return false;
		}
		Path root = repository.toRealPath();
		for (Map.Entry<String, JsonNode> input : inputs.properties()) {
			Path path = root.resolve(input.getKey()).normalize();
			if (!path.startsWith(root) || !Files.isRegularFile(path) || !path.toRealPath().startsWith(root)
					|| !input.getValue().isString()
					|| !input.getValue().asString().equals(digest(Files.readAllBytes(path)))) {
				return false;
			}
		}
		return true;
	}

	private static String digest(byte[] bytes) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
		}
		catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

}
