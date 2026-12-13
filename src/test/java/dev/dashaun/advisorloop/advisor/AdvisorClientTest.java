package dev.dashaun.advisorloop.advisor;

import dev.dashaun.advisorloop.telemetry.AdvisorTelemetry;
import io.micrometer.observation.ObservationRegistry;
import dev.dashaun.advisorloop.process.CommandResult;
import dev.dashaun.advisorloop.process.CommandRunner;
import dev.dashaun.advisorloop.support.TestProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class AdvisorClientTest {

	@TempDir
	Path repo;

	private AdvisorClient advisor;

	@BeforeEach
	void setUp() {
		var props = TestProperties.at(repo);
		advisor = new AdvisorClient(mock(CommandRunner.class), props, new AdvisorEnv(props),
				new AdvisorTelemetry(ObservationRegistry.NOOP));
	}

	private AdvisorRunResult classifyStdout(String stdout) {
		return advisor.classify(repo, new CommandResult(0, stdout, "", Duration.ZERO),
				AdvisorClient.ResultType.PLAN_GET);
	}

	/**
	 * Real `advisor upgrade-plan get` output captured from
	 * dashaun-demo/spring-petclinic-1.
	 */
	private static String realPlanOutput() throws IOException {
		try (InputStream in = AdvisorClientTest.class.getResourceAsStream("/upgrade-plan-get-with-plan.txt")) {
			return new String(in.readAllBytes(), StandardCharsets.UTF_8);
		}
	}

	@Test
	void a_real_plan_is_not_mistaken_for_no_upgrade() throws IOException {
		String output = realPlanOutput();
		// The trap: advisor opens a perfectly good plan with this line about the
		// build-config file.
		assertThat(output).contains("already up-to-date");
		assertThat(output).contains("Upgrade spring-boot");

		assertThat(classifyStdout(output).outcome())
			.as("matching 'up-to-date' here silently suppressed every upgrade PR")
			.isEqualTo(AdvisorOutcome.OK);
	}

	@Test
	void the_canonical_no_upgrade_phrase_is_detected() {
		assertThat(classifyStdout("No upgrade plans available").outcome())
			.isEqualTo(AdvisorOutcome.NO_UPGRADE_AVAILABLE);
	}

	@Test
	void the_no_upgrade_phrase_is_matched_case_insensitively() {
		assertThat(classifyStdout("no upgrade plans available for this project").outcome())
			.isEqualTo(AdvisorOutcome.NO_UPGRADE_AVAILABLE);
	}

	@Test
	void phrases_about_the_build_configuration_do_not_mean_no_upgrade() {
		// Each of these was previously a marker, and each appears alongside genuine
		// upgrades.
		for (String benign : new String[] { "Existing build-configuration is already up-to-date",
				"dependency is up to date", "already on the latest patch" }) {
			assertThat(classifyStdout(benign + "\n* Upgrade spring-boot from 3.4.x to 3.5.x").outcome())
				.as("%s must not suppress the upgrade path", benign)
				.isEqualTo(AdvisorOutcome.OK);
		}
	}

	@Test
	void exit_ten_with_a_plan_and_transitive_mapping_warnings_is_usable_only_for_plan_get() {
		String output = """
				Upgrade Plan for your Dependencies:
				  - Step 1:
				    * Upgrade java from 8 to 11

				Warnings:
				- There are no upgrade mappings configured for these transitive dependencies:
				  - com.netflix.eureka:eureka-core
				""";
		var result = new CommandResult(10, output, "", Duration.ZERO);

		assertThat(advisor.classify(repo, result, AdvisorClient.ResultType.PLAN_GET).outcome())
			.isEqualTo(AdvisorOutcome.OK);
		assertThat(advisor.classify(repo, result, AdvisorClient.ResultType.DEFAULT).outcome())
			.isEqualTo(AdvisorOutcome.ERRORED);
	}

	@Test
	void exit_ten_after_successfully_applying_an_upgrade_is_usable() {
		var result = new CommandResult(10, "Successfully applied upgrade.\n\nWarnings:\n", "", Duration.ZERO);

		assertThat(advisor.classify(repo, result, AdvisorClient.ResultType.PLAN_APPLY).outcome())
			.isEqualTo(AdvisorOutcome.OK);
		assertThat(advisor.classify(repo, result, AdvisorClient.ResultType.PLAN_GET).outcome())
			.isEqualTo(AdvisorOutcome.ERRORED);
	}

	@Test
	void exit_ten_without_a_plan_is_an_error() {
		var result = new CommandResult(10, "No upgrade plans available", "", Duration.ZERO);

		assertThat(advisor.classify(repo, result, AdvisorClient.ResultType.PLAN_GET).outcome())
			.isEqualTo(AdvisorOutcome.ERRORED);
	}

	@Test
	void an_error_file_takes_precedence_over_a_plan_with_warnings() throws IOException {
		writeReport("target", "upgrade-plan.json", "steps", "[{}]", 10, "BLOCKED");
		Path errors = Files.createDirectories(repo.resolve(".advisor/errors"));
		Files.writeString(errors.resolve("failure.log"), "Advisor failed");

		assertThat(
				advisor.classify(repo, new CommandResult(10, "", "", Duration.ZERO), AdvisorClient.ResultType.PLAN_GET)
					.outcome())
			.isEqualTo(AdvisorOutcome.ERRORED);
	}

	@Test
	void json_steps_take_precedence_over_console_output() throws IOException {
		writeReport("target", "upgrade-plan.json", "steps", "[{}]", 10, "BLOCKED");

		var result = new CommandResult(10, "No upgrade plan available.", "", Duration.ZERO);
		assertThat(advisor.classify(repo, result, AdvisorClient.ResultType.PLAN_GET).outcome())
			.isEqualTo(AdvisorOutcome.OK);
	}

	@Test
	void missing_mappings_come_from_excluded_projects_without_console_output() throws IOException {
		Path report = Files.createDirectories(repo.resolve("target/.advisor")).resolve("upgrade-plan.json");
		Files.writeString(report, """
				{
				  "steps": [],
				  "excludedProjects": [
				    {"project": "net.logstash.logback:logstash-logback-encoder", "exclusion": {}},
				    {"project": "com.netflix.eureka:eureka-core", "exclusion": {}},
				    {"project": "net.logstash.logback:logstash-logback-encoder"},
				    {"project": "spring-boot"}
				  ],
				  "executionMetadata": {"exitCode": 10, "status": "BLOCKED"}
				}
				""");

		var command = new CommandResult(10, "", "", Duration.ZERO);
		var result = advisor.classify(repo, command, AdvisorClient.ResultType.PLAN_GET);
		assertThat(result.reportedMissingMappings())
			.contains(List.of("net.logstash.logback:logstash-logback-encoder", "com.netflix.eureka:eureka-core"));
	}

	@Test
	void an_empty_gradle_json_plan_means_no_upgrade() throws IOException {
		writeReport("build", "upgrade-plan.json", "steps", "[]", 0, "SUCCEEDED");

		var result = new CommandResult(0, "", "", Duration.ZERO);
		var plan = advisor.classify(repo, result, AdvisorClient.ResultType.PLAN_GET);
		assertThat(plan.outcome()).isEqualTo(AdvisorOutcome.NO_UPGRADE_AVAILABLE);
		assertThat(plan.reportedMissingMappings()).contains(List.of());
	}

	@Test
	void json_reports_classify_apply_and_patch_without_console_output() throws IOException {
		writeReport("target", "upgrade-plan.json", "steps", "[{}]", 10, "BLOCKED");
		writeReport("target", "patch-upgrade.json", "patchUpgrades", "[{}]", 0, "SUCCEEDED");

		assertThat(advisor
			.classify(repo, new CommandResult(10, "", "", Duration.ZERO), AdvisorClient.ResultType.PLAN_APPLY)
			.outcome()).isEqualTo(AdvisorOutcome.OK);
		assertThat(advisor
			.classify(repo, new CommandResult(0, "", "", Duration.ZERO), AdvisorClient.ResultType.PATCH_APPLY)
			.outcome()).isEqualTo(AdvisorOutcome.OK);
	}

	@Test
	void a_failed_or_mismatched_report_cannot_authorize_an_upgrade() throws IOException {
		var command = new CommandResult(30, "", "", Duration.ZERO);
		writeReport("target", "upgrade-plan.json", "steps", "[{}]", 30, "FAILED");
		assertThat(advisor.classify(repo, command, AdvisorClient.ResultType.PLAN_GET).errored()).isTrue();

		writeReport("target", "upgrade-plan.json", "steps", "[{}]", 10, "BLOCKED");
		assertThat(advisor.classify(repo, command, AdvisorClient.ResultType.PLAN_GET).errored()).isTrue();
	}

	@Test
	void blocked_upgrades_and_excluded_artifacts_are_skipped_even_with_plan_steps() throws IOException {
		for (int exitCode : new int[] { 50, 60 }) {
			writeReport("target", "upgrade-plan.json", "steps", "[{}]", exitCode, "BLOCKED");
			var command = new CommandResult(exitCode, "", "", Duration.ZERO);
			assertThat(advisor.classify(repo, command, AdvisorClient.ResultType.PLAN_GET).blocked()).isTrue();
			assertThat(advisor.classify(repo, command, AdvisorClient.ResultType.PLAN_APPLY).blocked()).isTrue();
		}
	}

	@Test
	void no_steps_and_missing_mappings_is_blocked() throws IOException {
		writeReport("target", "upgrade-plan.json", "steps", "[]", 10, "BLOCKED");
		var command = new CommandResult(10, "", "", Duration.ZERO);

		assertThat(advisor.classify(repo, command, AdvisorClient.ResultType.PLAN_GET).blocked()).isTrue();
	}

	@Test
	void malformed_json_is_reported_as_an_error() throws IOException {
		Path report = writeReport("target", "upgrade-plan.json", "steps", "[]", 0, "SUCCEEDED");
		Files.writeString(report, "{");

		assertThat(classifyStdout("").diagnosticText()).contains("could not read JSON");
		assertThat(classifyStdout("").errored()).isTrue();
	}

	@Test
	void a_previous_plan_cannot_supply_the_result_for_a_retry() throws IOException {
		Path report = writeReport("target", "upgrade-plan.json", "steps", "[{}]", 10, "BLOCKED");
		var props = TestProperties.at(repo);
		CommandRunner runner = (dir, timeout, env, argv) -> {
			assertThat(report).doesNotExist();
			return new CommandResult(10, "", "", Duration.ZERO);
		};

		assertThat(
				new AdvisorClient(runner, props, new AdvisorEnv(props), new AdvisorTelemetry(ObservationRegistry.NOOP))
					.upgradePlanGet(repo)
					.errored())
			.isTrue();
	}

	private Path writeReport(String directory, String filename, String array, String entries, int exitCode,
			String status) throws IOException {
		Path report = Files.createDirectories(repo.resolve(directory).resolve(".advisor")).resolve(filename);
		return Files.writeString(report, """
				{"%s": %s, "executionMetadata": {"exitCode": %d, "status": "%s"}}
				""".formatted(array, entries, exitCode, status));
	}

	@Test
	void a_non_zero_exit_without_error_files_still_errors() {
		assertThat(advisor
			.classify(repo, new CommandResult(1, "", "boom", Duration.ZERO), AdvisorClient.ResultType.DEFAULT)
			.outcome()).isEqualTo(AdvisorOutcome.ERRORED);
	}

	@Test
	void build_config_generation_and_reuse_are_detected_from_output_and_files() throws IOException {
		assertThat(classifyStdout("Build configuration file does not exist! Generating it...").buildConfigStatus())
			.isEqualTo(BuildConfigStatus.GENERATED);
		assertThat(classifyStdout("Changes detected! Re-generating build configuration file...").buildConfigStatus())
			.isEqualTo(BuildConfigStatus.GENERATED);
		assertThat(classifyStdout("The build-configuration has been generated in target/.advisor/build-config.json")
			.buildConfigStatus()).isEqualTo(BuildConfigStatus.GENERATED);
		assertThat(classifyStdout("Existing build-configuration is already up-to-date").buildConfigStatus())
			.isEqualTo(BuildConfigStatus.REUSED);
		assertThat(classifyStdout("Upgrade Plan for your Dependencies:").buildConfigStatus())
			.isEqualTo(BuildConfigStatus.NONE);

		var props = TestProperties.at(repo);
		CommandRunner writesBuildConfig = (dir, timeout, env, argv) -> {
			try {
				Path advisorDir = Files.createDirectories(dir.resolve("target/.advisor"));
				Files.writeString(advisorDir.resolve("build-config.json"), "{\"generated\":true}");
			}
			catch (IOException e) {
				throw new UncheckedIOException(e);
			}
			return new CommandResult(0, "", "", Duration.ZERO);
		};
		var client = new AdvisorClient(writesBuildConfig, props, new AdvisorEnv(props),
				new AdvisorTelemetry(ObservationRegistry.NOOP));
		assertThat(client.upgradePlanGet(repo).buildConfigStatus()).isEqualTo(BuildConfigStatus.GENERATED);
	}

}
