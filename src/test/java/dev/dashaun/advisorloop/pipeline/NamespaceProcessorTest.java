package dev.dashaun.advisorloop.pipeline;

import dev.dashaun.advisorloop.telemetry.AdvisorTelemetry;
import io.micrometer.observation.ObservationRegistry;
import dev.dashaun.advisorloop.forge.Forge;
import dev.dashaun.advisorloop.forge.ForgeClient;
import dev.dashaun.advisorloop.forge.Target;
import dev.dashaun.advisorloop.forge.model.RepoSummary;
import dev.dashaun.advisorloop.support.TestProperties;
import dev.dashaun.advisorloop.ui.ActivityReporter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class NamespaceProcessorTest {

	@Test
	void two_repositories_run_concurrently_and_finish_before_the_namespace_returns(@TempDir Path workspace) {
		var forge = mock(ForgeClient.class);
		when(forge.forge()).thenReturn(Forge.GITHUB);
		var processor = mock(RepoProcessor.class);
		var started = new CountDownLatch(2);
		var overlapped = new CountDownLatch(2);
		when(forge.listRepos("acme"))
			.thenReturn(List.of(new RepoSummary("one", "acme/one", "main", false, false, false),
					new RepoSummary("two", "acme/two", "main", false, false, false)));
		doAnswer(invocation -> {
			started.countDown();
			if (started.await(5, TimeUnit.SECONDS)) {
				overlapped.countDown();
			}
			return null;
		}).when(processor).process(eq(forge), anyString(), eq("main"), eq(true));

		new NamespaceProcessor(processor, TestProperties.at(workspace), mock(ActivityReporter.class),
				new AdvisorTelemetry(ObservationRegistry.NOOP))
			.process(forge, new Target(Forge.GITHUB, "acme"), true, Set.of());

		assertThat(overlapped.getCount()).isZero();
		verify(processor, times(2)).process(eq(forge), anyString(), eq("main"), eq(true));
	}

	@Test
	void an_empty_filter_lets_everything_through() {
		assertThat(NamespaceProcessor.matches(Set.of(), "grp/widget")).isTrue();
		assertThat(NamespaceProcessor.matches(null, "grp/widget")).isTrue();
	}

	@Test
	void it_matches_on_the_full_slug_or_the_bare_name() {
		assertThat(NamespaceProcessor.matches(Set.of("grp/widget"), "grp/widget")).isTrue();
		assertThat(NamespaceProcessor.matches(Set.of("widget"), "grp/widget")).isTrue();
		assertThat(NamespaceProcessor.matches(Set.of("WIDGET"), "grp/widget")).isTrue();
	}

	@Test
	void it_excludes_anything_not_named() {
		assertThat(NamespaceProcessor.matches(Set.of("widget"), "grp/other")).isFalse();
	}

	@Test
	void a_bare_name_does_not_match_a_different_namespace_partially() {
		// "widget" must not match "grp/widget-extra"; the whole name has to line up.
		assertThat(NamespaceProcessor.matches(Set.of("widget"), "grp/widget-extra")).isFalse();
	}

}
