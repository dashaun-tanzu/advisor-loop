package dev.dashaun.advisorloop.files;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;

public final class DirectoryDeletion {

	private DirectoryDeletion() {
	}

	public static void deleteRecursively(Path dir) throws IOException {
		if (!Files.exists(dir))
			return;
		try (var paths = Files.walk(dir)) {
			for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
				Files.deleteIfExists(path);
			}
		}
	}

}
