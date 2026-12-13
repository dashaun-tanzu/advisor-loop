package dev.dashaun.advisorloop.mapping;

import dev.dashaun.advisorloop.config.AdvisorProperties;
import dev.dashaun.advisorloop.files.DirectoryDeletion;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

@Component
public class MappingSnapshots {

	private static final Logger log = LoggerFactory.getLogger(MappingSnapshots.class);

	private final AdvisorProperties props;

	public MappingSnapshots(AdvisorProperties props) {
		this.props = props;
	}

	public synchronized Snapshot open() {
		Path directory = null;
		try {
			Files.createDirectories(props.mappingWorkDir());
			directory = Files.createTempDirectory(props.mappingWorkDir(), "snapshot-");
			Map<String, byte[]> files = readMappings(props.mappingsDir());
			for (var file : files.entrySet()) {
				Files.write(directory.resolve(file.getKey()), file.getValue());
			}
			return new Snapshot(directory, revision(files));
		}
		catch (IOException e) {
			clean(directory);
			throw new UncheckedIOException("Could not snapshot mapping store", e);
		}
	}

	/**
	 * Publishes only if the validated snapshot still matches the committed base revision.
	 */
	public synchronized boolean publish(Snapshot snapshot) {
		if (!Files.isDirectory(snapshot.directory())) {
			return false;
		}
		Map<Path, byte[]> backups = new LinkedHashMap<>();
		try {
			Map<String, byte[]> current = readMappings(props.mappingsDir());
			if (!snapshot.revision().equals(revision(current))) {
				return false;
			}
			Files.createDirectories(props.mappingsDir());
			for (var file : readMappings(snapshot.directory()).entrySet()) {
				byte[] previous = current.get(file.getKey());
				if (!java.util.Arrays.equals(previous, file.getValue())) {
					Path target = props.mappingsDir().resolve(file.getKey());
					backups.put(target, previous);
					replace(target, file.getValue());
				}
			}
			return true;
		}
		catch (IOException e) {
			for (var backup : backups.entrySet()) {
				try {
					if (backup.getValue() == null) {
						Files.deleteIfExists(backup.getKey());
					}
					else {
						replace(backup.getKey(), backup.getValue());
					}
				}
				catch (IOException rollback) {
					e.addSuppressed(rollback);
				}
			}
			throw new UncheckedIOException("Could not publish validated mappings", e);
		}
	}

	private static void replace(Path target, byte[] bytes) throws IOException {
		Path temporary = Files.createTempFile(target.getParent(), ".mapping-", ".tmp");
		try {
			Files.write(temporary, bytes);
			Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
		}
		finally {
			Files.deleteIfExists(temporary);
		}
	}

	private static Map<String, byte[]> readMappings(Path directory) throws IOException {
		Map<String, byte[]> files = new LinkedHashMap<>();
		if (Files.isDirectory(directory)) {
			try (var paths = Files.list(directory)) {
				for (Path path : paths.filter(Files::isRegularFile)
					.filter(file -> file.getFileName().toString().endsWith(".json"))
					.sorted()
					.toList()) {
					files.put(path.getFileName().toString(), Files.readAllBytes(path));
				}
			}
		}
		return files;
	}

	private String revision(Map<String, byte[]> files) {
		MessageDigest hash;
		try {
			hash = MessageDigest.getInstance("SHA-256");
		}
		catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
		update(hash, props.mappings().mergeStrategy().getBytes(StandardCharsets.UTF_8));
		files.forEach((name, bytes) -> {
			update(hash, name.getBytes(StandardCharsets.UTF_8));
			update(hash, bytes);
		});
		return HexFormat.of().formatHex(hash.digest());
	}

	private static void update(MessageDigest hash, byte[] bytes) {
		hash.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
		hash.update(bytes);
	}

	private static void clean(Path directory) {
		if (directory != null) {
			try {
				DirectoryDeletion.deleteRecursively(directory);
			}
			catch (IOException e) {
				log.warn("Could not remove mapping snapshot {}", directory, e);
			}
		}
	}

	public record Snapshot(Path directory, String revision) implements AutoCloseable {

		@Override
		public void close() {
			clean(directory);
		}

	}

}
