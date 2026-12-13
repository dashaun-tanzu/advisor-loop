package dev.dashaun.advisorloop.pipeline;

import dev.dashaun.advisorloop.support.TestProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;

class NoOpCacheTest {

	private static final Instant NOW = Instant.parse("2026-08-18T12:00:00Z");

	@Test
	void missing_or_blank_key_inputs_disable_caching_without_throwing(@TempDir Path workspace) {
		var cache = new NoOpCache(TestProperties.at(workspace), Clock.fixed(NOW, ZoneOffset.UTC),
				Duration.ofMinutes(30));

		assertThat(cache.key(null, "1.7.3", "rev", "main")).isNull();
		assertThat(cache.key("   ", "1.7.3", "rev", "main")).isNull();
		assertThat(cache.key("commit", null, "rev", "main")).isNull();
		assertThat(cache.key("commit", "1.7.3", null, "main")).isNull();
		assertThat(cache.key("commit", "1.7.3", "rev", null)).isNull();
		assertThat(cache.key("commit", "1.7.3", "rev", "  ")).isNull();

		cache.remember("GITHUB/github.com/acme/app", "upgrade", null);
		assertThat(cache.hit("GITHUB/github.com/acme/app", "upgrade", null)).isFalse();
	}

	@Test
	void zero_or_negative_ttl_disables_caching(@TempDir Path workspace) {
		var props = TestProperties.at(workspace);
		var clock = Clock.fixed(NOW, ZoneOffset.UTC);

		for (Duration ttl : new Duration[] { Duration.ZERO, Duration.ofSeconds(-1) }) {
			var cache = new NoOpCache(props, clock, ttl);
			assertThat(cache.key("commit", "1.7.3", "rev", "main")).isNull();
			cache.remember("GITHUB/github.com/acme/app", "upgrade", "k");
			assertThat(cache.hit("GITHUB/github.com/acme/app", "upgrade", "k")).isFalse();
		}
	}

	@Test
	void repositories_operations_and_branches_are_isolated(@TempDir Path workspace) {
		var cache = new NoOpCache(TestProperties.at(workspace), Clock.fixed(NOW, ZoneOffset.UTC),
				Duration.ofMinutes(30));
		String mainKey = cache.key("commit-1", "1.7.3", "rev-1", "main");
		String masterKey = cache.key("commit-1", "1.7.3", "rev-1", "master");

		cache.remember("GITHUB/github.com/acme/app", "upgrade", mainKey);

		assertThat(cache.hit("GITHUB/github.com/acme/app", "upgrade", mainKey)).isTrue();
		assertThat(cache.hit("GITHUB/github.com/acme/app", "upgrade", masterKey)).isFalse();
		assertThat(cache.hit("GITHUB/github.com/acme/app", "patch", mainKey)).isFalse();
		assertThat(cache.hit("GITLAB/gitlab.com/acme/app", "upgrade", mainKey)).isFalse();
	}

	@Test
	void entries_expire_at_the_ttl_boundary(@TempDir Path workspace) {
		var props = TestProperties.at(workspace);
		var now = Clock.fixed(NOW, ZoneOffset.UTC);
		var ttl = Duration.ofMinutes(30);
		var writer = new NoOpCache(props, now, ttl);
		String key = writer.key("commit-1", "1.7.3", "rev-1", "main");
		writer.remember("GITHUB/github.com/acme/app", "patch", key);

		assertThat(new NoOpCache(props, Clock.offset(now, ttl.minusSeconds(1)), ttl).hit("GITHUB/github.com/acme/app",
				"patch", key))
			.isTrue();
		assertThat(new NoOpCache(props, Clock.offset(now, ttl), ttl).hit("GITHUB/github.com/acme/app", "patch", key))
			.isFalse();
	}

}
