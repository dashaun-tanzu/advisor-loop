package dev.dashaun.advisorloop.pipeline;

import dev.dashaun.advisorloop.advisor.AdvisorClient;
import dev.dashaun.advisorloop.advisor.AdvisorEnv;
import dev.dashaun.advisorloop.advisor.BuildConfigArtifacts;
import dev.dashaun.advisorloop.advisor.AdvisorErrorClassifier;
import dev.dashaun.advisorloop.advisor.AdvisorRunResult;
import dev.dashaun.advisorloop.advisor.UnmappedDependencyScanner;
import dev.dashaun.advisorloop.advisor.ErrorKind;
import dev.dashaun.advisorloop.config.AdvisorProperties;
import dev.dashaun.advisorloop.git.GitClient;
import dev.dashaun.advisorloop.forge.ForgeClient;
import dev.dashaun.advisorloop.forge.model.PrSummary;
import dev.dashaun.advisorloop.mapping.MappingAddition;
import dev.dashaun.advisorloop.mapping.MappingStore;
import dev.dashaun.advisorloop.mapping.MappingSnapshots;
import dev.dashaun.advisorloop.telemetry.AdvisorTelemetry;
import dev.dashaun.advisorloop.ui.Activity;
import dev.dashaun.advisorloop.ui.ActivityReporter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Runs one repository through advisor, opening an upgrade PR and a patch PR
 * independently.
 *
 * <p>
 * The two PRs are branched separately off the default branch so they never stack, and a
 * fresh (under 24h) PR of one kind does not block the other.
 */
@Component
public class RepoProcessor {

	private static final Logger log = LoggerFactory.getLogger(RepoProcessor.class);

	private static final DateTimeFormatter BRANCH_TS = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
		.withZone(ZoneOffset.UTC);

	private final AdvisorProperties props;

	private final GitClient git;

	private final AdvisorClient advisor;

	private final AdvisorErrorClassifier classifier;

	private final UnmappedDependencyScanner unmapped;

	private final MappingStore mappings;

	private final ActivityReporter reporter;

	private final Clock clock;

	private final AdvisorEnv env;

	private final MappingSnapshots snapshots;

	private final NoOpCache noOps;

	private final AdvisorTelemetry telemetry;

	public RepoProcessor(AdvisorProperties props, GitClient git, AdvisorClient advisor,
			AdvisorErrorClassifier classifier, UnmappedDependencyScanner unmapped, MappingStore mappings,
			ActivityReporter reporter, Clock clock, AdvisorEnv env, MappingSnapshots snapshots, NoOpCache noOps,
			AdvisorTelemetry telemetry) {
		this.props = props;
		this.git = git;
		this.advisor = advisor;
		this.classifier = classifier;
		this.unmapped = unmapped;
		this.mappings = mappings;
		this.reporter = reporter;
		this.clock = clock;
		this.env = env;
		this.snapshots = snapshots;
		this.noOps = noOps;
		this.telemetry = telemetry;
	}

	public void process(ForgeClient gh, String slug, String defaultBranch, boolean dryRun) {
		Path workdir = workdirFor(slug);
		if (workdir == null) {
			reporter.fail(slug, Activity.CLONE);
			return;
		}
		List<PrSummary> prs = gh.listOpenPrsByPrefix(slug, props.botPrefix());
		List<PrSummary> upgrades = prsForBranchPrefix(prs, props.branches().upgradePrefix());
		List<PrSummary> patches = prsForBranchPrefix(prs, props.branches().patchPrefix());
		boolean freshUpgrade = hasFreshPr(upgrades);
		boolean freshPatch = hasFreshPr(patches);
		if (freshUpgrade && freshPatch) {
			reporter.skip(slug, Activity.freshRequest(gh.forge()));
			return;
		}

		String branch = (defaultBranch == null || defaultBranch.isBlank()) ? gh.getDefaultBranch(slug) : defaultBranch;

		try {
			git.ensureFresh(gh, slug, workdir, branch);
		}
		catch (Exception e) {
			if (git.isCloned(workdir) && git.hasNoCommits(workdir)) {
				// An empty repository clones fine but has no branch to check out. Nothing
				// to do,
				// and reporting it as a failure would overstate the damage in the
				// summary.
				log.debug("{} is an empty repository; skipping", slug);
				return;
			}
			log.warn("clone/refresh failed for {}", slug, e);
			reporter.fail(slug, Activity.CLONE);
			return;
		}

		// Only Maven and Gradle projects are in scope; everything else is silently
		// ignored.
		if (!hasBuildFile(workdir)) {
			return;
		}

		if (freshUpgrade) {
			reporter.skip(slug, Activity.upgradeRequest(gh.forge()));
		}
		if (freshPatch) {
			reporter.skip(slug, Activity.patchRequest(gh.forge()));
		}

		boolean upgrade = !freshUpgrade && closeStalePrs(gh, slug, upgrades, dryRun);
		boolean patch = !freshPatch && closeStalePrs(gh, slug, patches, dryRun);
		if (!upgrade && !patch) {
			return;
		}
		String repository = gh.forge() + "/" + gh.host() + "/" + slug;
		String commit = git.revision(workdir);
		String version = commit == null || commit.isBlank() ? "" : advisor.version();
		Optional<BuildConfigArtifacts> artifacts = Optional.empty();
		BuildConfigTracker buildConfig = new BuildConfigTracker();
		try {
			if (upgrade) {
				AdvisorRunResult plan = null;
				try (var snapshot = snapshots.open()) {
					String key = noOps.key(commit, version, snapshot.revision(), branch);
					if (noOps.hit(repository, "upgrade", key)) {
						telemetry.recordNoOpCache("upgrade", "hit");
						reporter.skip(slug, Activity.UPGRADE_PLAN_GET);
					}
					else {
						if (key != null) {
							telemetry.recordNoOpCache("upgrade", "miss");
						}
						plan = resolveUpgradePlan(slug, workdir, snapshot, buildConfig);
						if (plan != null && plan.noUpgrade()) {
							noOps.remember(repository, "upgrade", key);
							if (key != null) {
								telemetry.recordNoOpCache("upgrade", "store");
							}
						}
						artifacts = BuildConfigArtifacts.capture(workdir, commit);
					}
				}
				if (plan != null && plan.ok()) {
					try (var applied = snapshots.open()) {
						env.withMappings(applied.directory(), () -> {
							runUpgrade(gh, slug, workdir, branch, dryRun, buildConfig);
							return null;
						});
					}
				}
			}
			if (patch) {
				try (var snapshot = snapshots.open()) {
					String key = noOps.key(commit, version, snapshot.revision(), branch);
					if (noOps.hit(repository, "patch", key)) {
						telemetry.recordNoOpCache("patch", "hit");
						reporter.skip(slug, Activity.patchRequest(gh.forge()));
					}
					else {
						if (key != null) {
							telemetry.recordNoOpCache("patch", "miss");
						}
						var reusable = artifacts;
						boolean noChanges = env.withMappings(snapshot.directory(),
								() -> runPatch(gh, slug, workdir, branch, dryRun, reusable, buildConfig));
						if (noChanges) {
							noOps.remember(repository, "patch", key);
							if (key != null) {
								telemetry.recordNoOpCache("patch", "store");
							}
						}
					}
				}
			}
		}
		finally {
			buildConfig.logSummary(slug);
		}
	}

	/**
	 * Installs the mappings named in each report before running Advisor again to validate
	 * them. Legacy errors can identify a single coordinate at a time.
	 * @return a usable plan, {@code null} when no plan could be produced
	 */
	private AdvisorRunResult resolveUpgradePlan(String slug, Path workdir, MappingSnapshots.Snapshot snapshot,
			BuildConfigTracker buildConfig) {
		Set<String> attempted = new HashSet<>();
		int budget = -1;
		AdvisorRunResult plan = env.withMappings(snapshot.directory(),
				() -> getUpgradePlan(slug, workdir, buildConfig));

		while (plan != null) {
			// A plan with steps is applied as-is. Mappings generated for its transitive
			// warnings carry no versions or recipes, and Advisor then inserts an
			// unrewritable step 1 for those projects, so upgrade-plan apply leaves no diff.
			if (plan.ok()) {
				return plan;
			}
			List<String> untried = requestedMappings(plan).stream()
				.distinct()
				.filter(coordinate -> !attempted.contains(coordinate))
				.toList();
			if (!plan.errored() && budget < 0 && !untried.isEmpty()) {
				budget = attempted.size() + untried.size();
				log.info("{} needs {} mapping(s)", slug, untried.size());
			}
			int remaining = plan.errored() ? 1 : Math.max(0, budget - attempted.size());
			List<String> coordinates = untried.stream().limit(remaining).toList();
			if (coordinates.isEmpty()) {
				boolean verifiedNoOp = plan.noUpgrade() && attempted.isEmpty()
						&& plan.reportedMissingMappings().filter(List::isEmpty).isPresent();
				return plan.ok() || verifiedNoOp ? plan : null;
			}

			attempted.addAll(coordinates);
			List<Map<String, byte[]>> generated;
			try (var committed = snapshots.open()) {
				generated = env.withMappings(committed.directory(), () -> mappings.generateBatch(coordinates));
			}
			plan = validateAndPublish(slug, workdir, coordinates, generated, attempted, buildConfig);
		}
		return null;
	}

	private AdvisorRunResult getUpgradePlan(String slug, Path workdir, BuildConfigTracker buildConfig) {
		AdvisorRunResult plan = advisor.upgradePlanGet(workdir);
		buildConfig.record(slug, "upgrade_plan_get", plan);
		reportUpgradePlan(slug, plan);
		return plan;
	}

	private void reportUpgradePlan(String slug, AdvisorRunResult plan) {
		if (plan.errored()) {
			reporter.fail(slug, Activity.UPGRADE_PLAN_GET);
		}
		else if (plan.blocked()) {
			reporter.skip(slug, Activity.UPGRADE_PLAN_GET);
		}
		else {
			reporter.success(slug, Activity.UPGRADE_PLAN_GET);
		}
	}

	private List<String> requestedMappings(AdvisorRunResult plan) {
		if (plan.errored()) {
			ErrorKind kind = classifier.classify(plan.diagnosticText());
			return kind instanceof ErrorKind.MissingMapping missing ? List.of(missing.coordinate()) : List.of();
		}
		return plan.reportedMissingMappings().orElseGet(() -> unmapped.scan(plan.command().combined()));
	}

	private AdvisorRunResult validateAndPublish(String slug, Path workdir, List<String> coordinates,
			List<Map<String, byte[]>> generated, Set<String> attempted, BuildConfigTracker buildConfig) {
		// If another repository committed first, validate against its newer mappings.
		for (int retry = 0; retry < 3; retry++) {
			try (var candidate = snapshots.open()) {
				ValidationAttempt attempt = env.withMappings(candidate.directory(),
						() -> installAndValidate(slug, workdir, coordinates, generated, attempted, buildConfig));
				if (attempt.acceptedPlan() == null) {
					reportValidation(slug, attempt);
					return null;
				}
				if (snapshots.publish(candidate)) {
					reportValidation(slug, attempt);
					return attempt.acceptedPlan();
				}
				log.debug("Mapping store changed while validating {}; retrying ({}/3)", slug, retry + 1);
			}
		}
		log.warn("Mapping store changed repeatedly while validating {}", slug);
		reporter.fail(slug, Activity.MAPPING_CREATE);
		return null;
	}

	private ValidationAttempt installAndValidate(String slug, Path workdir, List<String> coordinates,
			List<Map<String, byte[]>> generated, Set<String> attempted, BuildConfigTracker buildConfig) {
		List<MappingAddition> additions = new ArrayList<>();
		List<Boolean> createOutcomes = new ArrayList<>(coordinates.size());
		boolean accepted = false;
		try {
			for (int i = 0; i < coordinates.size(); i++) {
				Optional<MappingAddition> added = mappings.install(coordinates.get(i), generated.get(i));
				if (added.isPresent()) {
					additions.add(added.get());
					createOutcomes.add(true);
				}
				else {
					createOutcomes.add(false);
				}
			}
			if (additions.isEmpty()) {
				return new ValidationAttempt(null, createOutcomes, null, 0);
			}

			AdvisorRunResult plan = advisor.upgradePlanGet(workdir);
			buildConfig.record(slug, "upgrade_plan_get", plan);
			List<String> missing = requestedMappings(plan);
			accepted = plan.errored() ? missing.stream().anyMatch(coordinate -> !attempted.contains(coordinate))
					: additions.stream().noneMatch(addition -> missing.contains(addition.coordinate()));
			return new ValidationAttempt(accepted ? plan : null, createOutcomes, plan, accepted ? 0 : additions.size());
		}
		finally {
			if (!accepted) {
				rollbackMappings(additions);
			}
		}
	}

	private void reportValidation(String slug, ValidationAttempt attempt) {
		for (boolean created : attempt.createOutcomes()) {
			if (created) {
				reporter.success(slug, Activity.MAPPING_CREATE);
			}
			else {
				reporter.fail(slug, Activity.MAPPING_CREATE);
			}
		}
		if (attempt.validationPlan() != null) {
			reportUpgradePlan(slug, attempt.validationPlan());
		}
		for (int i = 0; i < attempt.rolledBack(); i++) {
			reporter.success(slug, Activity.MAPPING_ROLLBACK);
		}
	}

	private void rollbackMappings(List<MappingAddition> additions) {
		// Mappings may merge into the same file. Restore backups in reverse write order.
		for (MappingAddition addition : additions.reversed()) {
			mappings.rollback(addition);
		}
	}

	private void runUpgrade(ForgeClient gh, String slug, Path workdir, String defaultBranch, boolean dryRun,
			BuildConfigTracker buildConfig) {
		String branch = props.branches().upgradePrefix() + BRANCH_TS.format(clock.instant());
		if (!startBranch(slug, workdir, branch)) {
			reporter.fail(slug, Activity.UPGRADE_PLAN_APPLY);
			return;
		}
		AdvisorRunResult apply = advisor.upgradePlanApply(workdir);
		buildConfig.record(slug, "upgrade_plan_apply", apply);
		if (apply.blocked()) {
			reporter.skip(slug, Activity.UPGRADE_PLAN_APPLY);
			return;
		}
		if (apply.errored()) {
			reporter.fail(slug, Activity.UPGRADE_PLAN_APPLY);
			return;
		}
		reporter.success(slug, Activity.UPGRADE_PLAN_APPLY);
		openPr(gh, slug, workdir, defaultBranch, branch, Activity.upgradeRequest(gh.forge()),
				props.botPrefix() + " Spring Boot upgrade",
				"Generated by advisor-loop with `advisor upgrade-plan apply`.", dryRun);
	}

	private boolean runPatch(ForgeClient gh, String slug, Path workdir, String defaultBranch, boolean dryRun,
			Optional<BuildConfigArtifacts> artifacts, BuildConfigTracker buildConfig) {
		// Start from a pristine default branch so the patch PR never contains the upgrade
		// commit.
		try {
			git.resetTo(workdir, defaultBranch);
		}
		catch (Exception e) {
			log.warn("reset before patch failed for {}", slug, e);
			reporter.fail(slug, Activity.PATCH_APPLY);
			return false;
		}
		artifacts.ifPresent(saved -> buildConfig.recordRestore(saved.restore(workdir, git.revision(workdir))));
		String branch = props.branches().patchPrefix() + BRANCH_TS.format(clock.instant());
		if (!startBranch(slug, workdir, branch)) {
			reporter.fail(slug, Activity.PATCH_APPLY);
			return false;
		}
		AdvisorRunResult patch = advisor.patchApply(workdir);
		buildConfig.record(slug, "patch_apply", patch);
		if (patch.blocked()) {
			reporter.skip(slug, Activity.PATCH_APPLY);
			return false;
		}
		if (patch.errored()) {
			reporter.fail(slug, Activity.PATCH_APPLY);
			return false;
		}
		reporter.success(slug, Activity.PATCH_APPLY);
		boolean noChanges = openPr(gh, slug, workdir, defaultBranch, branch, Activity.patchRequest(gh.forge()),
				props.botPrefix() + " Dependency patch upgrades",
				"Generated by advisor-loop with `advisor patch apply`.", dryRun);
		return patch.noUpgrade() && noChanges;
	}

	private record ValidationAttempt(AdvisorRunResult acceptedPlan, List<Boolean> createOutcomes,
			AdvisorRunResult validationPlan, int rolledBack) {
	}

	private final class BuildConfigTracker {

		private int generated;

		private int rebuilt;

		private int reused;

		private int restored;

		void record(String slug, String command, AdvisorRunResult result) {
			if (result == null) {
				return;
			}
			switch (result.buildConfigStatus()) {
				case GENERATED -> {
					generated++;
					if (generated == 1) {
						telemetry.recordBuildConfig(command, "generated");
					}
					else {
						rebuilt++;
						telemetry.recordBuildConfig(command, "rebuilt");
						log.info("{} rebuilt Advisor build configuration during {} (generation #{} in this pass)", slug,
								command, generated);
					}
				}
				case REUSED -> {
					reused++;
					telemetry.recordBuildConfig(command, "reused");
				}
				case NONE -> {
				}
			}
		}

		void recordRestore(boolean restoredNow) {
			if (restoredNow) {
				restored++;
				telemetry.recordBuildConfig("patch_apply", "restored");
			}
			else {
				telemetry.recordBuildConfig("patch_apply", "restore_skipped");
			}
		}

		void logSummary(String slug) {
			if (generated > 0 || reused > 0 || restored > 0) {
				log.debug("{} build-config summary: generated={}, rebuilt={}, reused={}, restored={}", slug, generated,
						rebuilt, reused, restored);
			}
		}

	}

	private boolean startBranch(String slug, Path workdir, String branch) {
		try {
			git.setIdentity(workdir);
			git.checkoutNewBranch(workdir, branch);
			return true;
		}
		catch (Exception e) {
			log.warn("could not create branch {} on {}", branch, slug, e);
			return false;
		}
	}

	/** Commits, pushes and opens a PR when advisor actually changed something. */
	private boolean openPr(ForgeClient gh, String slug, Path workdir, String base, String head, String activity,
			String title, String body, boolean dryRun) {
		try {
			if (!git.hasChanges(workdir)) {
				reporter.skip(slug, activity);
				return true;
			}
			git.addAll(workdir);
			git.commit(workdir, title);
			git.push(workdir, head, dryRun);
			gh.createPr(slug, base, head, title, body, dryRun);
			reporter.success(slug, activity);
		}
		catch (Exception e) {
			log.warn("{} failed for {}", activity, slug, e);
			reporter.fail(slug, activity);
		}
		return false;
	}

	private static List<PrSummary> prsForBranchPrefix(List<PrSummary> prs, String prefix) {
		return prs.stream().filter(pr -> pr.headRefName() != null && pr.headRefName().startsWith(prefix)).toList();
	}

	private boolean hasFreshPr(List<PrSummary> prs) {
		return prs.stream().anyMatch(pr -> ageOf(pr).compareTo(props.staleness()) < 0);
	}

	/**
	 * @return true when this kind of PR is ready for a replacement
	 */
	private boolean closeStalePrs(ForgeClient gh, String slug, List<PrSummary> prs, boolean dryRun) {
		for (PrSummary pr : prs) {
			try {
				gh.closePr(slug, pr.number(), dryRun);
				gh.deleteBranch(slug, pr.headRefName(), dryRun);
				reporter.success(slug, Activity.staleRequestDelete(gh.forge()));
			}
			catch (Exception e) {
				log.warn("could not delete stale PR {}#{}", slug, pr.number(), e);
				reporter.fail(slug, Activity.staleRequestDelete(gh.forge()));
				return false;
			}
		}
		return true;
	}

	private Path workdirFor(String slug) {
		String[] parts = slug.split("/", 2);
		if (parts.length != 2 || parts[0].isBlank() || parts[1].isBlank())
			return null;
		return props.workspace().resolve(parts[0]).resolve(parts[1]);
	}

	private Duration ageOf(PrSummary pr) {
		return pr.createdAt() == null ? Duration.ZERO : Duration.between(pr.createdAt(), clock.instant());
	}

	private static boolean hasBuildFile(Path repoDir) {
		return Files.exists(repoDir.resolve("pom.xml")) || Files.exists(repoDir.resolve("build.gradle"))
				|| Files.exists(repoDir.resolve("build.gradle.kts"));
	}

}
