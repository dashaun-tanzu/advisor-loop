package dev.dashaun.advisorloop.pipeline;

import dev.dashaun.advisorloop.config.AdvisorProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.util.HexFormat;

@Component
public class NoOpCache {

	private static final Logger log = LoggerFactory.getLogger(NoOpCache.class);

	private final Path directory;

	private final Clock clock;

	private final Duration ttl;

	public NoOpCache(AdvisorProperties props, Clock clock, @Value("${advisor.no-op-cache-ttl:PT30M}") Duration ttl) {
		this.directory = props.workspace().resolve(".no-op-cache");
		this.clock = clock;
		this.ttl = ttl;
	}

	boolean hit(String repository, String operation, String key) {
		if (!enabled(key)) {
			return false;
		}
		Path entry = entry(repository, operation);
		try {
			if (!Files.isRegularFile(entry)) {
				return false;
			}
			var age = Duration.between(Files.getLastModifiedTime(entry).toInstant(), clock.instant());
			return !age.isNegative() && age.compareTo(ttl) < 0 && Files.readString(entry).equals(key);
		}
		catch (IOException e) {
			log.debug("Could not read no-op cache entry {}", entry, e);
			return false;
		}
	}

	void remember(String repository, String operation, String key) {
		if (!enabled(key)) {
			return;
		}
		Path temporary = null;
		try {
			Files.createDirectories(directory);
			temporary = Files.createTempFile(directory, ".pending-", ".tmp");
			Files.writeString(temporary, key);
			Files.setLastModifiedTime(temporary, java.nio.file.attribute.FileTime.from(clock.instant()));
			Files.move(temporary, entry(repository, operation), StandardCopyOption.ATOMIC_MOVE,
					StandardCopyOption.REPLACE_EXISTING);
		}
		catch (IOException e) {
			log.debug("Could not save no-op cache entry for {}", repository, e);
		}
		finally {
			if (temporary != null) {
				try {
					Files.deleteIfExists(temporary);
				}
				catch (IOException e) {
					log.debug("Could not clean no-op cache temporary file {}", temporary, e);
				}
			}
		}
	}

	private boolean enabled(String key) {
		return key != null && !ttl.isZero() && !ttl.isNegative();
	}

	String key(String commit, String version, String revision, String branch) {
		if (ttl.isZero() || ttl.isNegative() || isBlank(commit) || isBlank(version) || isBlank(revision)
				|| isBlank(branch)) {
			return null;
		}
		return fingerprint(commit, version, revision, branch);
	}

	private Path entry(String repository, String operation) {
		return directory.resolve(fingerprint(repository, operation));
	}

	private static boolean isBlank(String value) {
		return value == null || value.isBlank();
	}

	private static String fingerprint(String... parts) {
		try {
			MessageDigest hash = MessageDigest.getInstance("SHA-256");
			for (String part : parts) {
				byte[] bytes = part.getBytes(StandardCharsets.UTF_8);
				hash.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
				hash.update(bytes);
			}
			return HexFormat.of().formatHex(hash.digest());
		}
		catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}

}
