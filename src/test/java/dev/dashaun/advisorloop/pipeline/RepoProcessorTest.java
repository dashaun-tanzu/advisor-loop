package dev.dashaun.advisorloop.pipeline;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import dev.dashaun.advisorloop.advisor.AdvisorClient;
import dev.dashaun.advisorloop.advisor.AdvisorEnv;
import dev.dashaun.advisorloop.advisor.AdvisorErrorClassifier;
import dev.dashaun.advisorloop.advisor.AdvisorOutcome;
import dev.dashaun.advisorloop.advisor.AdvisorRunResult;
import dev.dashaun.advisorloop.advisor.BuildConfigStatus;
import dev.dashaun.advisorloop.advisor.UnmappedDependencyScanner;
import dev.dashaun.advisorloop.config.AdvisorProperties;
import dev.dashaun.advisorloop.git.GitClient;
import dev.dashaun.advisorloop.forge.Forge;
import dev.dashaun.advisorloop.forge.ForgeClient;
import dev.dashaun.advisorloop.forge.model.PrSummary;
import dev.dashaun.advisorloop.mapping.MappingAddition;
import dev.dashaun.advisorloop.mapping.MappingStore;
import dev.dashaun.advisorloop.mapping.MappingSnapshots;
import dev.dashaun.advisorloop.process.CommandResult;
import dev.dashaun.advisorloop.support.TestProperties;
import dev.dashaun.advisorloop.telemetry.AdvisorTelemetry;
import dev.dashaun.advisorloop.ui.ActivityReporter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RepoProcessorTest {

	private static final String SLUG = "acme/widget";

	private static final Instant NOW = Instant.parse("2026-08-18T12:00:00Z");

	@TempDir
	Path workspace;

	private AdvisorProperties props;

	private GitClient git;

	private ForgeClient gh;

	private AdvisorClient advisor;

	private MappingStore mappings;

	private ByteArrayOutputStream out;

	private SimpleMeterRegistry meters;

	private AdvisorEnv advisorEnv;

	private RepoProcessor processor;

	private Path repoDir;

	@BeforeEach
	void setUp() throws IOException {
		props = TestProperties.at(workspace);
		git = mock(GitClient.class);
		gh = mock(ForgeClient.class);
		when(gh.forge()).thenReturn(Forge.GITHUB);
		when(gh.host()).thenReturn("github.com");
		advisor = mock(AdvisorClient.class);
		mappings = mock(MappingStore.class);
		when(mappings.generateBatch(any())).thenAnswer(invocation -> {
			List<String> coordinates = invocation.getArgument(0);
			return coordinates.stream().map(coordinate -> Map.<String, byte[]>of()).toList();
		});
		out = new ByteArrayOutputStream();
		meters = new SimpleMeterRegistry();
		advisorEnv = new AdvisorEnv(props);
		ActivityReporter reporter = new ActivityReporter(new PrintStream(out, true, StandardCharsets.UTF_8), meters);
		processor = new RepoProcessor(props, git, advisor, new AdvisorErrorClassifier(props),
				new UnmappedDependencyScanner(props), mappings, reporter, Clock.fixed(NOW, ZoneOffset.UTC), advisorEnv,
				new MappingSnapshots(props),
				new NoOpCache(props, Clock.fixed(NOW, ZoneOffset.UTC), Duration.ofMinutes(30)),
				new AdvisorTelemetry(ObservationRegistry.NOOP, meters));

		repoDir = workspace.resolve("acme").resolve("widget");
		Files.createDirectories(repoDir);
		Files.writeString(repoDir.resolve("pom.xml"), "<project/>");

		when(gh.listOpenPrsByPrefix(anyString(), anyString())).thenReturn(List.of());
		when(advisor.upgradePlanGet(any())).thenReturn(ok());
		when(advisor.upgradePlanApply(any())).thenReturn(ok());
		when(advisor.patchApply(any())).thenReturn(ok());
		when(git.hasChanges(any())).thenReturn(true);
	}

	private String output() {
		return out.toString(StandardCharsets.UTF_8);
	}

	private static AdvisorRunResult ok() {
		return new AdvisorRunResult(AdvisorOutcome.OK, new CommandResult(0, "plan", "", Duration.ZERO), List.of());
	}

	private static AdvisorRunResult noUpgrade() {
		return new AdvisorRunResult(AdvisorOutcome.NO_UPGRADE_AVAILABLE,
				new CommandResult(0, "no upgrade available", "", Duration.ZERO), List.of());
	}

	private static AdvisorRunResult errored(String message) {
		return new AdvisorRunResult(AdvisorOutcome.ERRORED, new CommandResult(1, "", message, Duration.ZERO),
				List.of(message));
	}

	private static PrSummary pr(int number, String head, Instant createdAt) {
		return new PrSummary(number, "[AdvisorBot] something", "https://x/" + number, head, "main", createdAt, "OPEN");
	}

	private MappingAddition addition(String coordinate) {
		return new MappingAddition(coordinate, List.of(workspace.resolve("mappings/x.json")), Map.of());
	}

	@Test
	void a_healthy_repo_opens_both_an_upgrade_and_a_patch_pr() {
		processor.process(gh, SLUG, "main", false);

		assertThat(output()).contains("upgrade PR", "patch PR");
		verify(gh).createPr(eq(SLUG), eq("main"), org.mockito.ArgumentMatchers.startsWith("advisorbot/upgrade-"),
				anyString(), anyString(), eq(false));
		verify(gh).createPr(eq(SLUG), eq("main"), org.mockito.ArgumentMatchers.startsWith("advisorbot/patch-"),
				anyString(), anyString(), eq(false));
	}

	@Test
	void a_blocked_upgrade_plan_still_allows_a_patch() {
		when(advisor.upgradePlanGet(any())).thenReturn(
				new AdvisorRunResult(AdvisorOutcome.BLOCKED, new CommandResult(50, "", "", Duration.ZERO), List.of()));

		processor.process(gh, SLUG, "main", false);

		verify(advisor, never()).upgradePlanApply(any());
		verify(advisor).patchApply(repoDir);
		assertThat(output()).containsPattern("upgrade-plan get\\s+skip").contains("patch PR");
	}

	@Test
	void the_patch_branch_starts_from_a_clean_default_branch_so_the_prs_do_not_stack() {
		processor.process(gh, SLUG, "main", false);

		// Without this reset the patch PR would also contain the upgrade commit.
		verify(git).resetTo(repoDir, "main");
	}

	@Test
	void a_missing_mapping_is_generated_and_then_validated_by_a_second_upgrade_plan_get() {
		when(advisor.upgradePlanGet(any())).thenReturn(errored("no mapping found for io.acme:widget-core"))
			.thenReturn(ok());
		when(mappings.install(eq("io.acme:widget-core"), any()))
			.thenReturn(Optional.of(addition("io.acme:widget-core")));

		processor.process(gh, SLUG, "main", false);

		verify(mappings).install(eq("io.acme:widget-core"), any());
		verify(mappings, never()).rollback(any());
		verify(advisor, times(2)).upgradePlanGet(repoDir);
		assertThat(output()).contains("mapping create", "upgrade PR");
	}

	@Test
	void legacy_errors_can_report_one_missing_mapping_at_a_time() {
		when(advisor.upgradePlanGet(any())).thenReturn(errored("no mapping found for io.acme:one"))
			.thenReturn(errored("no mapping found for io.acme:two"))
			.thenReturn(ok());
		when(mappings.install(anyString(), any())).thenAnswer(i -> Optional.of(addition(i.getArgument(0))));

		processor.process(gh, SLUG, "main", false);

		verify(mappings).install(eq("io.acme:one"), any());
		verify(mappings).install(eq("io.acme:two"), any());
		// The first mapping was accepted once advisor moved on to asking for the second.
		verify(mappings, never()).rollback(any());
	}

	@Test
	void an_unmapped_dependency_reported_on_the_success_path_triggers_mapping_create() {
		// Advisor exits 0, writes no error files, names the coordinate, then claims there
		// is
		// nothing to upgrade. Before the fix this repo silently got no mapping and no
		// upgrade.
		String unmappedOutput = """
				Please request your administrator to configure the projects of the following dependencies:
					- io.pivotal.spring.cloud:cloudfoundry-certificate-truster
						uses:
							- spring-framework
				No upgrade plans available - your project seems to be up to date.
				""";
		when(advisor.upgradePlanGet(any()))
			.thenReturn(new AdvisorRunResult(AdvisorOutcome.NO_UPGRADE_AVAILABLE,
					new CommandResult(0, unmappedOutput, "", Duration.ZERO), List.of()))
			.thenReturn(ok());
		when(mappings.install(eq("io.pivotal.spring.cloud:cloudfoundry-certificate-truster"), any()))
			.thenReturn(Optional.of(addition("io.pivotal.spring.cloud:cloudfoundry-certificate-truster")));

		processor.process(gh, SLUG, "main", false);

		verify(mappings).install(eq("io.pivotal.spring.cloud:cloudfoundry-certificate-truster"), any());
		verify(mappings, never()).rollback(any());
		assertThat(output()).contains("mapping create", "upgrade PR");
	}

	@Test
	void the_mapping_loop_uses_json_coordinates_instead_of_console_coordinates() {
		String console = "Add upgrade mappings for these dependencies:\n- io.acme:console-only";
		when(advisor.upgradePlanGet(any()))
			.thenReturn(new AdvisorRunResult(AdvisorOutcome.BLOCKED, new CommandResult(10, console, "", Duration.ZERO),
					List.of(), Optional.of(List.of("io.acme:reported"))))
			.thenReturn(new AdvisorRunResult(AdvisorOutcome.OK, new CommandResult(0, console, "", Duration.ZERO),
					List.of(), Optional.of(List.of())));
		when(mappings.install(eq("io.acme:reported"), any())).thenReturn(Optional.of(addition("io.acme:reported")));

		processor.process(gh, SLUG, "main", false);

		verify(mappings).install(eq("io.acme:reported"), any());
		verify(mappings, never()).install(eq("io.acme:console-only"), any());
		verify(advisor).upgradePlanApply(repoDir);
	}

	@Test
	void a_mapping_that_advisor_still_asks_for_is_rolled_back() {
		// The generated mapping did not satisfy advisor, so it must not be left in the
		// store.
		String stillAsking = """
				Please request your administrator to configure the projects of the following dependencies:
					- io.acme:stubborn
				No upgrade plans available - your project seems to be up to date.
				""";
		MappingAddition added = addition("io.acme:stubborn");
		when(advisor.upgradePlanGet(any())).thenReturn(new AdvisorRunResult(AdvisorOutcome.NO_UPGRADE_AVAILABLE,
				new CommandResult(0, stillAsking, "", Duration.ZERO), List.of()));
		when(mappings.install(eq("io.acme:stubborn"), any())).thenReturn(Optional.of(added));

		processor.process(gh, SLUG, "main", false);

		verify(mappings, times(1)).install(eq("io.acme:stubborn"), any());
		verify(mappings).rollback(added);
		assertThat(output()).contains("mapping rollback");
	}

	@Test
	void all_reported_mappings_are_created_before_the_next_plan_get() {
		when(advisor.upgradePlanGet(any())).thenReturn(asking("io.acme:one", "io.acme:two", "io.acme:three"))
			.thenReturn(ok());
		when(mappings.install(anyString(), any())).thenAnswer(i -> Optional.of(addition(i.getArgument(0))));

		processor.process(gh, SLUG, "main", false);

		var order = org.mockito.Mockito.inOrder(advisor, mappings);
		order.verify(advisor).upgradePlanGet(repoDir);
		order.verify(mappings).install(eq("io.acme:one"), any());
		order.verify(mappings).install(eq("io.acme:two"), any());
		order.verify(mappings).install(eq("io.acme:three"), any());
		order.verify(advisor).upgradePlanGet(repoDir);
		verify(advisor, times(2)).upgradePlanGet(repoDir);
		verify(mappings, never()).rollback(any());
		assertThat(output()).contains("upgrade PR");
	}

	@Test
	void the_budget_stops_the_loop_when_advisor_keeps_naming_new_dependencies() {
		// The first list had two entries, so two attempts is the whole turn even if
		// advisor
		// keeps finding more. The rest are left for the next pass.
		when(advisor.upgradePlanGet(any())).thenReturn(asking("io.acme:one", "io.acme:two"))
			.thenReturn(asking("io.acme:three"));
		when(mappings.install(anyString(), any())).thenAnswer(i -> Optional.of(addition(i.getArgument(0))));

		processor.process(gh, SLUG, "main", false);

		verify(mappings, times(2)).install(anyString(), any());
	}

	@Test
	void a_rejected_batch_is_rolled_back_in_reverse_install_order() {
		MappingAddition first = addition("io.acme:one");
		MappingAddition second = addition("io.acme:two");
		when(advisor.upgradePlanGet(any())).thenReturn(asking("io.acme:one", "io.acme:two"))
			.thenReturn(asking("io.acme:one"));
		when(mappings.install(eq("io.acme:one"), any())).thenReturn(Optional.of(first));
		when(mappings.install(eq("io.acme:two"), any())).thenReturn(Optional.of(second));

		processor.process(gh, SLUG, "main", false);

		var order = org.mockito.Mockito.inOrder(mappings);
		order.verify(mappings).rollback(second);
		order.verify(mappings).rollback(first);
		verify(advisor, never()).upgradePlanApply(any());
	}

	@Test
	void another_repository_can_patch_while_a_private_mapping_snapshot_is_validated() throws Exception {
		String otherSlug = "acme/other";
		Path otherDir = Files.createDirectories(workspace.resolve(otherSlug));
		Files.writeString(otherDir.resolve("pom.xml"), "<project/>");
		PrSummary freshPatch = pr(10, "advisorbot/patch-20260818-000000", NOW);
		PrSummary freshUpgrade = pr(11, "advisorbot/upgrade-20260818-000000", NOW);
		when(gh.listOpenPrsByPrefix(eq(SLUG), anyString())).thenReturn(List.of(freshPatch));
		when(gh.listOpenPrsByPrefix(eq(otherSlug), anyString())).thenReturn(List.of(freshUpgrade));
		var validationStarted = new CountDownLatch(1);
		var finishValidation = new CountDownLatch(1);
		var otherRefreshed = new CountDownLatch(1);
		var patchStarted = new CountDownLatch(1);
		var addition = addition("io.acme:one");
		when(mappings.install(eq("io.acme:one"), any())).thenReturn(Optional.of(addition));
		when(advisor.upgradePlanGet(repoDir)).thenReturn(asking("io.acme:one")).thenAnswer(invocation -> {
			validationStarted.countDown();
			assertThat(finishValidation.await(5, TimeUnit.SECONDS)).isTrue();
			return asking("io.acme:one");
		});
		org.mockito.Mockito.doAnswer(invocation -> {
			otherRefreshed.countDown();
			return null;
		}).when(git).ensureFresh(gh, otherSlug, otherDir, "main");
		when(advisor.patchApply(otherDir)).thenAnswer(invocation -> {
			patchStarted.countDown();
			return ok();
		});

		try (var workers = Executors.newFixedThreadPool(2)) {
			var first = workers.submit(() -> processor.process(gh, SLUG, "main", true));
			try {
				assertThat(validationStarted.await(5, TimeUnit.SECONDS)).isTrue();
				var second = workers.submit(() -> processor.process(gh, otherSlug, "main", true));
				assertThat(otherRefreshed.await(5, TimeUnit.SECONDS)).isTrue();
				assertThat(patchStarted.await(5, TimeUnit.SECONDS)).isTrue();
				finishValidation.countDown();
				second.get(5, TimeUnit.SECONDS);
				first.get(5, TimeUnit.SECONDS);
			}
			finally {
				finishValidation.countDown();
			}
		}
		var order = org.mockito.Mockito.inOrder(mappings, advisor);
		order.verify(advisor).patchApply(otherDir);
		order.verify(mappings).rollback(addition);
	}

	@Test
	void a_failed_creation_does_not_stop_the_remaining_mappings() {
		when(advisor.upgradePlanGet(any())).thenReturn(asking("io.acme:one", "io.acme:two"))
			.thenReturn(asking("io.acme:one"));
		when(mappings.install(eq("io.acme:one"), any())).thenReturn(Optional.empty());
		when(mappings.install(eq("io.acme:two"), any())).thenReturn(Optional.of(addition("io.acme:two")));

		processor.process(gh, SLUG, "main", false);

		verify(mappings).install(eq("io.acme:one"), any());
		verify(mappings).install(eq("io.acme:two"), any());
		verify(mappings, never()).rollback(any());
		verify(advisor, times(2)).upgradePlanGet(repoDir);
	}

	private static AdvisorRunResult asking(String... coordinates) {
		return new AdvisorRunResult(AdvisorOutcome.BLOCKED, new CommandResult(10, "", "", Duration.ZERO), List.of(),
				Optional.of(List.of(coordinates)));
	}

	@Test
	void a_plan_with_steps_is_applied_without_generating_mappings_for_its_transitive_warnings() {
		// Advisor 1.7.3 exits 10 with a usable plan and lists unmapped transitive
		// dependencies. Mapping them inserts an unrewritable step 1 and apply leaves no diff.
		when(advisor.upgradePlanGet(any()))
			.thenReturn(new AdvisorRunResult(AdvisorOutcome.OK, new CommandResult(10, "plan", "", Duration.ZERO),
					List.of(), Optional.of(List.of("com.netflix.eureka:eureka-core"))));

		processor.process(gh, SLUG, "main", false);

		verify(mappings, never()).generateBatch(any());
		verify(mappings, never()).install(anyString(), any());
		verify(advisor, times(1)).upgradePlanGet(repoDir);
		verify(advisor).upgradePlanApply(repoDir);
		assertThat(output()).contains("upgrade PR");
	}

	@Test
	void a_genuinely_up_to_date_repo_generates_no_mappings() {
		when(advisor.upgradePlanGet(any())).thenReturn(noUpgrade());

		processor.process(gh, SLUG, "main", false);

		verify(mappings, never()).install(anyString(), any());
		assertThat(output()).contains("patch PR");
	}

	@Test
	void a_mapping_that_breaks_the_mapping_files_is_rolled_back() {
		MappingAddition added = addition("io.acme:widget-core");
		when(advisor.upgradePlanGet(any())).thenReturn(errored("no mapping found for io.acme:widget-core"))
			.thenReturn(errored("Duplicate mapping for slug widget"));
		when(mappings.install(eq("io.acme:widget-core"), any())).thenReturn(Optional.of(added));

		processor.process(gh, SLUG, "main", false);

		verify(mappings).rollback(added);
		assertThat(output()).contains("mapping rollback");
	}

	@Test
	void a_mapping_that_does_not_resolve_the_error_is_rolled_back() {
		MappingAddition added = addition("io.acme:widget-core");
		// Advisor asks for the same coordinate again: the generated mapping did not help.
		when(advisor.upgradePlanGet(any())).thenReturn(errored("no mapping found for io.acme:widget-core"))
			.thenReturn(errored("no mapping found for io.acme:widget-core"));
		when(mappings.install(eq("io.acme:widget-core"), any())).thenReturn(Optional.of(added));

		processor.process(gh, SLUG, "main", false);

		verify(mappings, times(1)).install(eq("io.acme:widget-core"), any());
		verify(mappings).rollback(added);
	}

	@Test
	void no_upgrade_available_still_attempts_a_patch() {
		when(advisor.upgradePlanGet(any())).thenReturn(noUpgrade());

		processor.process(gh, SLUG, "main", false);

		verify(advisor, never()).upgradePlanApply(any());
		verify(advisor).patchApply(repoDir);
		assertThat(output()).contains("patch PR");
	}

	@Test
	void a_pr_older_than_the_staleness_window_is_deleted_and_recreated() {
		PrSummary stale = pr(7, "advisorbot/upgrade-20260101-000000", NOW.minus(Duration.ofHours(25)));
		when(gh.listOpenPrsByPrefix(anyString(), anyString())).thenReturn(List.of(stale));

		processor.process(gh, SLUG, "main", false);

		verify(gh).closePr(SLUG, 7, false);
		verify(gh).deleteBranch(SLUG, "advisorbot/upgrade-20260101-000000", false);
		assertThat(output()).contains("stale PR delete");
		// and it is recreated in the same pass
		verify(gh).createPr(eq(SLUG), anyString(), org.mockito.ArgumentMatchers.startsWith("advisorbot/upgrade-"),
				anyString(), anyString(), anyBoolean());
	}

	@Test
	void a_stale_upgrade_is_left_alone_if_a_fresh_upgrade_also_exists() {
		PrSummary fresh = pr(8, "advisorbot/upgrade-20260818-000000", NOW.minus(Duration.ofHours(3)));
		PrSummary stale = pr(7, "advisorbot/upgrade-20260101-000000", NOW.minus(Duration.ofHours(25)));
		when(gh.listOpenPrsByPrefix(anyString(), anyString())).thenReturn(List.of(stale, fresh));

		processor.process(gh, SLUG, "main", false);

		verify(gh, never()).closePr(anyString(), anyInt(), anyBoolean());
		verify(advisor, never()).upgradePlanGet(any());
		verify(advisor).patchApply(repoDir);
	}

	@Test
	void a_fresh_upgrade_pr_allows_only_a_patch() {
		PrSummary freshUpgrade = pr(9, "advisorbot/upgrade-20260818-000000", NOW.minus(Duration.ofHours(2)));
		when(gh.listOpenPrsByPrefix(anyString(), anyString())).thenReturn(List.of(freshUpgrade));

		processor.process(gh, SLUG, "main", false);

		verify(advisor, never()).buildConfigGet(any());
		verify(advisor, never()).upgradePlanGet(any());
		verify(advisor, never()).upgradePlanApply(any());
		verify(advisor).patchApply(repoDir);
		verify(gh).createPr(eq(SLUG), eq("main"), org.mockito.ArgumentMatchers.startsWith("advisorbot/patch-"),
				anyString(), anyString(), eq(false));
	}

	@Test
	void a_fresh_patch_pr_allows_only_an_upgrade() {
		PrSummary freshPatch = pr(10, "advisorbot/patch-20260818-000000", NOW.minus(Duration.ofHours(2)));
		when(gh.listOpenPrsByPrefix(anyString(), anyString())).thenReturn(List.of(freshPatch));

		processor.process(gh, SLUG, "main", false);

		verify(advisor).upgradePlanApply(repoDir);
		verify(advisor, never()).patchApply(any());
		verify(gh).createPr(eq(SLUG), eq("main"), org.mockito.ArgumentMatchers.startsWith("advisorbot/upgrade-"),
				anyString(), anyString(), eq(false));
	}

	@Test
	void a_stale_upgrade_is_replaced_while_a_fresh_patch_remains_open() {
		PrSummary freshPatch = pr(11, "advisorbot/patch-20260818-000000", NOW.minus(Duration.ofHours(1)));
		PrSummary staleUpgrade = pr(12, "advisorbot/upgrade-20260101-000000", NOW.minus(Duration.ofHours(30)));
		when(gh.listOpenPrsByPrefix(anyString(), anyString())).thenReturn(List.of(freshPatch, staleUpgrade));

		processor.process(gh, SLUG, "main", false);

		verify(gh).closePr(SLUG, 12, false);
		verify(gh, never()).closePr(eq(SLUG), eq(11), anyBoolean());
		verify(advisor).upgradePlanApply(repoDir);
		verify(advisor, never()).patchApply(any());
	}

	@Test
	void fresh_upgrade_and_patch_prs_skip_advisor_entirely() {
		PrSummary freshPatch = pr(10, "advisorbot/patch-20260818-000000", NOW.minus(Duration.ofHours(2)));
		PrSummary freshUpgrade = pr(11, "advisorbot/upgrade-20260818-000000", NOW.minus(Duration.ofHours(2)));
		when(gh.listOpenPrsByPrefix(anyString(), anyString())).thenReturn(List.of(freshPatch, freshUpgrade));

		processor.process(gh, SLUG, "main", false);

		verify(git, never()).ensureFresh(any(), anyString(), any(), anyString());
		verify(advisor, never()).buildConfigGet(any());
		verify(advisor, never()).upgradePlanGet(any());
		verify(advisor, never()).patchApply(any());
		assertThat(output()).contains("fresh PR", "skip");
	}

	@Test
	void a_repo_without_a_build_file_produces_no_output_at_all() throws IOException {
		Files.delete(repoDir.resolve("pom.xml"));

		processor.process(gh, SLUG, "main", false);

		assertThat(output()).isEmpty();
		verify(advisor, never()).buildConfigGet(any());
	}

	@Test
	void a_gradle_repo_is_in_scope() throws IOException {
		Files.delete(repoDir.resolve("pom.xml"));
		Files.writeString(repoDir.resolve("build.gradle"), "plugins {}");

		processor.process(gh, SLUG, "main", false);

		verify(advisor).upgradePlanGet(repoDir);
	}

	@Test
	void verified_no_ops_are_reused_until_a_relevant_input_changes() throws IOException {
		when(git.revision(repoDir)).thenReturn("commit-1");
		when(advisor.version()).thenReturn("1.7.3");
		var empty = new AdvisorRunResult(AdvisorOutcome.NO_UPGRADE_AVAILABLE,
				new CommandResult(0, "", "", Duration.ZERO), List.of(), Optional.of(List.of()));
		when(advisor.upgradePlanGet(repoDir)).thenReturn(empty);
		when(advisor.patchApply(repoDir)).thenReturn(empty);
		when(git.hasChanges(repoDir)).thenReturn(false);

		processor.process(gh, SLUG, "main", true);
		processor.process(gh, SLUG, "main", true);
		verify(advisor, times(1)).upgradePlanGet(repoDir);
		verify(advisor, times(1)).patchApply(repoDir);

		Files.createDirectories(props.mappingsDir());
		Files.writeString(props.mappingsDir().resolve("new.json"), "{}");
		processor.process(gh, SLUG, "main", true);
		when(git.revision(repoDir)).thenReturn("commit-2");
		processor.process(gh, SLUG, "main", true);
		when(advisor.version()).thenReturn("1.7.4");
		processor.process(gh, SLUG, "main", true);
		verify(advisor, times(4)).upgradePlanGet(repoDir);
		verify(advisor, times(4)).patchApply(repoDir);
	}

	@Test
	void expired_no_ops_are_retried() {
		var now = Clock.fixed(NOW, ZoneOffset.UTC);
		var ttl = Duration.ofMinutes(30);
		new NoOpCache(props, now, ttl).remember(SLUG, "patch", "key");

		assertThat(new NoOpCache(props, Clock.offset(now, ttl.minusSeconds(1)), ttl).hit(SLUG, "patch", "key"))
			.isTrue();
		assertThat(new NoOpCache(props, Clock.offset(now, ttl), ttl).hit(SLUG, "patch", "key")).isFalse();
	}

	@Test
	void when_advisor_makes_no_changes_no_pr_is_opened() {
		when(git.hasChanges(any())).thenReturn(false);

		processor.process(gh, SLUG, "main", false);

		verify(gh, never()).createPr(anyString(), anyString(), anyString(), anyString(), anyString(), anyBoolean());
	}

	@Test
	void dry_run_never_pushes_or_opens_a_pr() {
		processor.process(gh, SLUG, "main", true);

		// Both PRs still go through the same call path; the dry-run flag is what
		// suppresses them.
		verify(git).push(any(), org.mockito.ArgumentMatchers.startsWith("advisorbot/upgrade-"), eq(true));
		verify(git).push(any(), org.mockito.ArgumentMatchers.startsWith("advisorbot/patch-"), eq(true));
		verify(gh, times(2)).createPr(anyString(), anyString(), anyString(), anyString(), anyString(), eq(true));
		verify(gh, never()).createPr(anyString(), anyString(), anyString(), anyString(), anyString(), eq(false));
	}

	@Test
	void a_failed_upgrade_plan_does_not_apply_an_upgrade() {
		when(advisor.upgradePlanGet(any())).thenReturn(errored("boom"));

		processor.process(gh, SLUG, "main", false);

		assertThat(output()).contains("upgrade-plan get", "fail");
		verify(advisor, never()).upgradePlanApply(any());
		verify(advisor).patchApply(repoDir);
	}

	@Test
	void an_empty_repository_is_not_counted_as_a_failure() {
		// Cloning an empty repo succeeds, then `checkout <default>` fails because there
		// is no commit.
		org.mockito.Mockito.doThrow(new IllegalStateException("pathspec 'main' did not match"))
			.when(git)
			.ensureFresh(any(), anyString(), any(), anyString());
		when(git.isCloned(any())).thenReturn(true);
		when(git.hasNoCommits(any())).thenReturn(true);

		processor.process(gh, SLUG, "main", false);

		assertThat(output()).isEmpty();
	}

	@Test
	void a_clone_failure_is_reported_and_does_not_throw() {
		org.mockito.Mockito.doThrow(new IllegalStateException("network"))
			.when(git)
			.ensureFresh(any(), anyString(), any(), anyString());
		when(git.isCloned(any())).thenReturn(true);
		when(git.hasNoCommits(any())).thenReturn(false); // a real repo, genuinely
															// unreachable

		Logger logger = (Logger) LoggerFactory.getLogger(RepoProcessor.class);
		ListAppender<ILoggingEvent> events = new ListAppender<>();
		boolean wasAdditive = logger.isAdditive();
		events.start();
		logger.addAppender(events);
		logger.setAdditive(false);
		try {
			processor.process(gh, SLUG, "main", false);
		}
		finally {
			logger.setAdditive(wasAdditive);
			logger.detachAppender(events);
			events.stop();
		}

		assertThat(output()).contains("clone", "fail");
		assertThat(events.list).anySatisfy(event -> {
			assertThat(event.getLevel()).isEqualTo(Level.WARN);
			assertThat(event.getFormattedMessage()).contains("clone/refresh failed", SLUG);
			assertThat(event.getThrowableProxy().getMessage()).isEqualTo("network");
		});
	}

	@Test
	void a_publish_conflict_revalidates_against_the_newer_store_without_duplicate_activity_rows() throws Exception {
		AtomicInteger validations = new AtomicInteger();
		when(mappings.install(eq("io.acme:one"), any())).thenAnswer(invocation -> {
			Path target = advisorEnv.directory().resolve("one.json");
			Files.writeString(target, "{\"slug\":\"one\",\"coordinates\":[\"io.acme:one\"],\"rewrite\":{}}");
			return Optional.of(new MappingAddition("io.acme:one", List.of(target), Map.of()));
		});
		when(advisor.upgradePlanGet(repoDir)).thenReturn(asking("io.acme:one")).thenAnswer(invocation -> {
			if (validations.incrementAndGet() == 1) {
				// Simulate another repository committing a mapping during our validation.
				Files.createDirectories(props.mappingsDir());
				Files.writeString(props.mappingsDir().resolve("other.json"),
						"{\"slug\":\"other\",\"coordinates\":[\"io.other:lib\"],\"rewrite\":{}}");
			}
			else {
				assertThat(advisorEnv.directory().resolve("other.json")).exists();
			}
			return ok();
		});

		processor.process(gh, SLUG, "main", false);

		assertThat(validations.get()).isEqualTo(2);
		assertThat(props.mappingsDir().resolve("one.json")).exists();
		assertThat(props.mappingsDir().resolve("other.json")).exists();
		assertThat(output().lines().filter(line -> line.contains("mapping create")).count()).isEqualTo(1);
		verify(advisor).upgradePlanApply(repoDir);
	}

	@Test
	void repeated_publish_conflicts_report_failure_and_skip_upgrade_apply() {
		AtomicInteger counter = new AtomicInteger();
		when(mappings.install(eq("io.acme:one"), any())).thenReturn(Optional.of(addition("io.acme:one")));
		when(advisor.upgradePlanGet(repoDir)).thenReturn(asking("io.acme:one")).thenAnswer(invocation -> {
			Files.createDirectories(props.mappingsDir());
			Files.writeString(props.mappingsDir().resolve("other-" + counter.incrementAndGet() + ".json"), "{}");
			return ok();
		});

		processor.process(gh, SLUG, "main", false);

		assertThat(counter.get()).isEqualTo(3);
		assertThat(output().lines().filter(line -> line.contains("mapping create")).toList())
			.allSatisfy(line -> assertThat(line).contains("fail"))
			.hasSize(1);
		verify(advisor, never()).upgradePlanApply(any());
	}

	@Test
	void unverified_no_ops_are_not_cached_and_cache_metrics_are_recorded() {
		when(git.revision(repoDir)).thenReturn("commit-1");
		when(advisor.version()).thenReturn("1.7.3");
		// Console-only NO_UPGRADE_AVAILABLE has no JSON report, and OK patch without
		// changes has no empty patch report.
		when(advisor.upgradePlanGet(repoDir)).thenReturn(noUpgrade());
		when(advisor.patchApply(repoDir)).thenReturn(ok());
		when(git.hasChanges(repoDir)).thenReturn(false);

		processor.process(gh, SLUG, "main", true);
		processor.process(gh, SLUG, "main", true);

		verify(advisor, times(2)).upgradePlanGet(repoDir);
		verify(advisor, times(2)).patchApply(repoDir);
		assertThat(meters.get("advisor.loop.no_op_cache")
			.tags("operation", "upgrade", "outcome", "miss")
			.counter()
			.count()).isEqualTo(2.0);
		assertThat(meters.find("advisor.loop.no_op_cache").tags("outcome", "hit").counter()).isNull();
	}

	@Test
	void a_patch_only_repo_reuses_the_cached_empty_upgrade_plan_while_still_patching() {
		when(git.revision(repoDir)).thenReturn("commit-1");
		when(advisor.version()).thenReturn("1.7.3");
		var emptyPlan = new AdvisorRunResult(AdvisorOutcome.NO_UPGRADE_AVAILABLE,
				new CommandResult(0, "", "", Duration.ZERO), List.of(), Optional.of(List.of()));
		when(advisor.upgradePlanGet(repoDir)).thenReturn(emptyPlan);
		when(advisor.patchApply(repoDir)).thenReturn(ok());
		when(git.hasChanges(repoDir)).thenReturn(true);

		processor.process(gh, SLUG, "main", true);
		processor.process(gh, SLUG, "main", true);

		verify(advisor, times(1)).upgradePlanGet(repoDir);
		verify(advisor, times(2)).patchApply(repoDir);
		assertThat(meters.get("advisor.loop.no_op_cache")
			.tags("operation", "upgrade", "outcome", "store")
			.counter()
			.count()).isEqualTo(1.0);
		assertThat(
				meters.get("advisor.loop.no_op_cache").tags("operation", "upgrade", "outcome", "hit").counter().count())
			.isEqualTo(1.0);
	}

	@Test
	void build_config_is_restored_after_reset_when_commit_and_inputs_match_and_never_calls_build_config_get()
			throws Exception {
		when(git.revision(repoDir)).thenReturn("commit-1");
		String pomHash = HexFormat.of()
			.formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(repoDir.resolve("pom.xml"))));
		when(advisor.upgradePlanGet(repoDir)).thenAnswer(invocation -> {
			Path advisorDir = Files.createDirectories(repoDir.resolve("target/.advisor"));
			Files.writeString(advisorDir.resolve("build-config.json"), "{\"cached\":true}");
			Files.writeString(advisorDir.resolve("inputs-hashes.json"), "{\"pom.xml\":\"" + pomHash + "\"}");
			return ok().withBuildConfigStatus(BuildConfigStatus.GENERATED);
		});
		when(advisor.upgradePlanApply(repoDir)).thenReturn(ok().withBuildConfigStatus(BuildConfigStatus.REUSED));
		org.mockito.Mockito.doAnswer(invocation -> {
			Files.deleteIfExists(repoDir.resolve("target/.advisor/build-config.json"));
			Files.deleteIfExists(repoDir.resolve("target/.advisor/inputs-hashes.json"));
			return null;
		}).when(git).resetTo(repoDir, "main");
		AtomicBoolean restoredBeforePatch = new AtomicBoolean();
		when(advisor.patchApply(repoDir)).thenAnswer(invocation -> {
			restoredBeforePatch.set(Files.exists(repoDir.resolve("target/.advisor/build-config.json"))
					&& Files.exists(repoDir.resolve("target/.advisor/inputs-hashes.json")));
			return ok().withBuildConfigStatus(BuildConfigStatus.REUSED);
		});

		processor.process(gh, SLUG, "main", true);

		verify(advisor, never()).buildConfigGet(any());
		assertThat(restoredBeforePatch.get()).isTrue();
		assertThat(meters.get("advisor.loop.build_config")
			.tags("command", "upgrade_plan_get", "status", "generated")
			.counter()
			.count()).isEqualTo(1.0);
		assertThat(meters.get("advisor.loop.build_config")
			.tags("command", "upgrade_plan_apply", "status", "reused")
			.counter()
			.count()).isEqualTo(1.0);
		assertThat(meters.get("advisor.loop.build_config")
			.tags("command", "patch_apply", "status", "restored")
			.counter()
			.count()).isEqualTo(1.0);
		assertThat(meters.get("advisor.loop.build_config")
			.tags("command", "patch_apply", "status", "reused")
			.counter()
			.count()).isEqualTo(1.0);
		assertThat(meters.find("advisor.loop.build_config").tags("status", "rebuilt").counter()).isNull();
	}

	@Test
	void build_config_is_not_restored_when_reset_moves_to_a_different_commit_and_same_pass_rebuilds_are_measured()
			throws Exception {
		when(git.revision(repoDir)).thenReturn("commit-1", "commit-2");
		String pomHash = HexFormat.of()
			.formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(repoDir.resolve("pom.xml"))));
		when(advisor.upgradePlanGet(repoDir)).thenAnswer(invocation -> {
			Path advisorDir = Files.createDirectories(repoDir.resolve("target/.advisor"));
			Files.writeString(advisorDir.resolve("build-config.json"), "{\"cached\":true}");
			Files.writeString(advisorDir.resolve("inputs-hashes.json"), "{\"pom.xml\":\"" + pomHash + "\"}");
			return ok().withBuildConfigStatus(BuildConfigStatus.GENERATED);
		});
		when(advisor.upgradePlanApply(repoDir)).thenReturn(ok().withBuildConfigStatus(BuildConfigStatus.GENERATED));
		org.mockito.Mockito.doAnswer(invocation -> {
			Files.deleteIfExists(repoDir.resolve("target/.advisor/build-config.json"));
			Files.deleteIfExists(repoDir.resolve("target/.advisor/inputs-hashes.json"));
			return null;
		}).when(git).resetTo(repoDir, "main");
		AtomicBoolean presentBeforePatch = new AtomicBoolean(true);
		when(advisor.patchApply(repoDir)).thenAnswer(invocation -> {
			presentBeforePatch.set(Files.exists(repoDir.resolve("target/.advisor/build-config.json")));
			return ok();
		});

		processor.process(gh, SLUG, "main", true);

		assertThat(presentBeforePatch.get()).isFalse();
		assertThat(meters.get("advisor.loop.build_config")
			.tags("command", "upgrade_plan_get", "status", "generated")
			.counter()
			.count()).isEqualTo(1.0);
		assertThat(meters.get("advisor.loop.build_config")
			.tags("command", "upgrade_plan_apply", "status", "rebuilt")
			.counter()
			.count()).isEqualTo(1.0);
		assertThat(meters.get("advisor.loop.build_config")
			.tags("command", "patch_apply", "status", "restore_skipped")
			.counter()
			.count()).isEqualTo(1.0);
	}

}
